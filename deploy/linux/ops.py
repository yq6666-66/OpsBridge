"""OpsBridge single-host delivery. Python 3.10+ and Docker Compose v2+."""
import argparse
import hashlib
import ipaddress
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import ssl
import subprocess
import sys
import tempfile
import urllib.request
import zipfile

ROOT = Path(__file__).resolve().parent
FILES = ("ops.py", "recovery.py", "acceptance.py", "drill_v3.py", "gateway.conf", "compose.yaml", "prometheus.yml",
         "datasource.yml", "images.json", "Dockerfile", "connectors.yaml", "lab-network.yaml")
BASE = ("database", "cache", "gateway", "api")
MONITOR = ("prometheus", "grafana", "node")


def check(ok, text):
    if not ok:
        raise SystemExit(text)


def cmd(*args, output=False, **kwargs):
    if output:
        return subprocess.check_output(args, **kwargs).decode().strip()
    subprocess.run(args, check=True, **kwargs)


def sha(path):
    with path.open("rb") as f:
        h = hashlib.sha256()
        for chunk in iter(lambda: f.read(4 << 20), b""):
            h.update(chunk)
        return h.hexdigest()


def dump(path, obj):
    with path.open("x", encoding="utf8") as file:
        json.dump(obj, file, indent=2, ensure_ascii=False)


def read(path):
    return json.loads(path.read_text("utf8"))


def image_id(ref):
    r = subprocess.run(["docker", "image", "inspect", ref, "--format", "{{.Id}}"],
                       capture_output=True, text=True)
    return r.stdout.strip() if r.returncode == 0 else None


def ensure_image(ref):
    if not image_id(ref):
        cmd("docker", "pull", ref)
    return image_id(ref)


def safe_tag(ref, target):
    current = image_id(target)
    check(not current or current == image_id(ref), f"Image tag conflict: {target}")
    if not current:
        cmd("docker", "tag", ref, target)


def build(jar, monitor):
    with zipfile.ZipFile(jar) as z:
        check("BOOT-INF/classes/static/index.html" in z.namelist(), "Build the JAR with -Pwith-web")
    digest = sha(jar)
    recipe = sha(ROOT / "Dockerfile")
    refs = read(ROOT / "images.json")
    lock = {"jar_sha256": digest, "dockerfile_sha256": recipe, "images": {}, "platform": platform()}
    with tempfile.TemporaryDirectory() as t:
        shutil.copy2(jar, Path(t) / "application.jar")
        shutil.copy2(ROOT / "Dockerfile", t)
        cmd("docker", "build", "--network=none", "--provenance=false", "--iidfile", Path(t)/"built.id", t)
        built = image_id((Path(t)/"built.id").read_text().strip())
        check(built, "Build did not create a local application image")
        app = f"opsbridge-delivery/api:{digest[:24]}-{built.split(':')[-1][:16]}"
        safe_tag(built, app)
    lock["images"]["api"] = {"image": app, "id": image_id(app)}
    for service in BASE[:-1] + (MONITOR if monitor else ()):
        ref = refs[service]
        digest = ensure_image(ref)
        tag = "opsbridge-delivery/" + service + ":" + digest.split(":")[-1][:24]
        safe_tag(ref, tag)
        lock["images"][service] = {"image": tag, "id": digest, "source": ref}
    return lock


def platform():
    return cmd("docker", "info", "--format", "{{.OSType}}/{{.Architecture}}", output=True)


def offline_pack(dest, jar, monitor):
    check(not dest.exists(), "Choose a new package directory")
    lock = build(jar, monitor)
    dest.mkdir(parents=True)
    for name in FILES:
        shutil.copy2(ROOT / name, dest)
    docs = ROOT.parent.parent / "docs"
    for name in ("D06-linux.md", "D10-recovery.md", "D12-cutover.md"):
        body=(docs/name).read_text(encoding="utf8")
        (dest/name).write_text(body.replace("(../deploy/linux/ops.py)","(ops.py)"),encoding="utf8")
    dump(dest / "release.json", lock)
    with zipfile.ZipFile(jar) as archive:
        for name in archive.namelist():
            if name.startswith("BOOT-INF/classes/db/migration/") and name.endswith(".sql"):
                (dest / Path(name).name).write_bytes(archive.read(name))
        dump(dest / "dependencies.json", sorted(x.split("/")[-1] for x in archive.namelist()
                                               if x.startswith("BOOT-INF/lib/") and x.endswith(".jar")))
    cmd("docker", "image", "save", "-o", dest / "images.tar", *[v["image"] for v in lock["images"].values()])
    dump(dest / "checksums.json", {p.name: sha(p) for p in dest.iterdir() if p.is_file()})
    print("Record this SHA256 separately:", sha(dest / "checksums.json"))


def offline_load(trusted):
    check(sha(ROOT / "checksums.json") == trusted, "Package index checksum mismatch")
    checks = read(ROOT / "checksums.json")
    for name in (*FILES, "release.json", "images.tar"):
        check(name in checks, f"Missing checksum: {name}")
    for name, digest in checks.items():
        check(name == Path(name).name and sha(ROOT / name) == digest, f"File checksum mismatch: {name}")
    lock = read(ROOT / "release.json")
    check(lock["platform"] == platform(), "Docker architecture mismatch")
    for v in lock["images"].values():
        check(image_id(v["image"]) in {None, v["id"]}, "Image tag conflicts with existing image")
    cmd("docker", "image", "load", "-i", ROOT / "images.tar")
    return lock


def empty_project(project):
    for resource in ("volume", "container", "network"):
        flags = ["-a"] if resource=="container" else []
        entities=cmd("docker",resource,"ls","-q",*flags,"--filter","label=com.docker.compose.project="+project,
                     output=True)
        check(not entities, "Project already has resources. Reuse its existing state directory.")


def init(state, args):
    check(not state.exists(), "Use a new state directory. No changes made.")
    check(re.fullmatch(r"opsbridge_[a-z0-9_]{1,35}", args.project), "Use an opsbridge_* project name")
    networks={}
    if args.lab_subnet:
        check(args.isolated and args.listen=="127.0.0.1","Lab subnets require isolated loopback")
        net=ipaddress.IPv4Network(args.lab_subnet)
        check(net.prefixlen==24 and net.subnet_of(ipaddress.IPv4Network("10.0.0.0/8")),
              "Select an unused 10.x.y.0/24 subnet")
        entry,backend=net.subnets()
        networks={"OB_LAB_ENTRY":str(entry),"OB_LAB_BACKEND":str(backend)}
    empty_project(args.project)
    state.mkdir(mode=0o700, parents=True)
    tls = state / "tls"
    tls.mkdir(mode=0o700)
    if args.local_tls:
        check(args.listen == "127.0.0.1", "Local TLS requires 127.0.0.1")
        cmd("openssl","req","-x509","-newkey","rsa:3072","-nodes","-days","30",
            "-subj","/CN=localhost", "-addext","subjectAltName=DNS:localhost,IP:127.0.0.1",
            "-keyout",tls/"server.key","-out",tls/"server.crt", stderr=subprocess.DEVNULL)
    else:
        check(args.cert and args.key, "Provide --cert and --key, or --local-tls for local testing")
        shutil.copyfile(args.cert, tls/"server.crt")
        shutil.copyfile(args.key, tls/"server.key")
    cfg = {"OB_"+key: secrets.token_hex(24) for key in
           ("BOOTSTRAP","GRAFANA_PASSWORD","DB_PASSWORD","ROOT_PASSWORD")}
    cfg.update(OB_PORT=str(args.port), OB_LISTEN=args.listen, OB_GRAFANA_PORT=str(args.grafana_port),
               OB_PROJECT=args.project, OB_JOBS="false" if args.isolated else "true")
    cfg.update(networks)
    dump(state / "config.json", cfg)
    print("Credentials written to the protected config.json. Keep it outside source control.")


def bind_check(addr, port):
    with socket.socket() as s:
        try:
            s.bind((addr, int(port)))
        except OSError as e:
            raise SystemExit(f"Port unavailable {addr}:{port}") from e


class Deployment:
    def __init__(self, state, lock):
        self.state = state
        self.lock = lock
        self.cfg = read(state/"config.json")
        self.project = self.cfg["OB_PROJECT"]
        self.monitor = "prometheus" in lock["images"]
        self.env = {k: v for k, v in os.environ.items() if not k.startswith(("COMPOSE_", "OB_"))}
        self.env.update(self.cfg)
        self.env["OB_TLS_DIR"] = str(state/"tls")
        for key, v in lock["images"].items():
            self.env[f"OB_{key.upper()}_IMAGE"] = v["image"]
        self.compose = ["docker", "compose", "-p", self.project, "-f", str(ROOT/"compose.yaml")]
        if self.cfg.get("OB_LAB_ENTRY"):
            check(self.cfg["OB_LISTEN"]=="127.0.0.1" and self.cfg["OB_JOBS"]=="false",
                  "Lab subnets require isolated loopback")
            self.compose.extend(["-f",str(ROOT/"lab-network.yaml")])
        mqtt=self.cfg.get("OB_MQTT_URL","")
        if mqtt or self.cfg.get("OB_AI_ENABLED")=="true":
            check(self.cfg["OB_JOBS"]=="true","Isolated deployments cannot load connectors")
            network=self.cfg.get("OB_CONNECTOR_NETWORK","")
            check(re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9_.-]{0,62}",network)
                  and network not in ("bridge","host","none"), "Provide an approved connector network")
            if mqtt:
                check(re.fullmatch(r"ssl://[a-zA-Z0-9.-]+:[0-9]{1,5}",mqtt)
                      and 0 < int(mqtt.split(":")[-1]) <= 65535
                      and re.fullmatch(r"[a-zA-Z0-9_-]{1,24}",self.cfg.get("OB_MQTT_ENV",""))
                      and self.cfg.get("OB_MQTT_USER") and self.cfg.get("OB_MQTT_PASSWORD"),
                      "MQTT requires a TLS host, port, environment, user and password")
            self.compose.extend(["-f",str(ROOT/"connectors.yaml")])
        if self.monitor:
            self.compose.extend(["--profile","monitor"])

    def dc(self, *args, **kw):
        return cmd(*self.compose, *args, env=self.env, **kw)

    def preflight(self):
        check(platform() == self.lock["platform"] and platform().startswith("linux/"), "Wrong platform")
        check(shutil.disk_usage(self.state).free >= 2 * 1024**3, "Less than 2 GiB free on state filesystem")
        check(os.access(self.state, os.W_OK), "State directory not writable")
        for key in ("DB_PASSWORD","ROOT_PASSWORD","BOOTSTRAP","GRAFANA_PASSWORD"):
            check(len(self.cfg["OB_"+key]) >= 12, f"Missing secret {key}")
        tls = self.state/"tls"
        ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER).load_cert_chain(tls/"server.crt", tls/"server.key")
        cmd("openssl","x509","-in",tls/"server.crt","-checkend","86400","-noout")
        for svc in BASE + (MONITOR if self.monitor else ()):
            v = self.lock["images"][svc]
            check(v["id"] and image_id(v["image"]) == v["id"], f"Image missing or changed: {svc}")
        self.dc("config","--quiet")
        running = self.dc("ps","--status","running","--services",output=True).splitlines()
        if "gateway" not in running:
            bind_check(self.cfg["OB_LISTEN"], self.cfg["OB_PORT"])
        else:
            expected=self.cfg["OB_LISTEN"]+":"+self.cfg["OB_PORT"]
            check(self.dc("port","gateway","443",output=True)==expected,
                  "Existing HTTPS binding changed. Stop the old gateway before switching ports.")
        if self.monitor and "grafana" not in running:
            bind_check("127.0.0.1", self.cfg["OB_GRAFANA_PORT"])
        print("Preflight passed:", self.project, self.lock["platform"])

    def up(self):
        self.preflight()
        self.dc("up","-d","--no-build","--pull","never","--wait","--wait-timeout","300")
        self.dc("ps")

    def verify(self, host):
        url=f'https://{host}:{self.cfg["OB_PORT"]}'
        context=ssl.create_default_context()
        context.load_verify_locations(cafile=str(self.state/"tls"/"server.crt"))
        opener=urllib.request.build_opener(urllib.request.ProxyHandler({}), urllib.request.HTTPSHandler(context=context))
        for path in ("/","/healthz","/api/v1/session"):
            with opener.open(url+path,timeout=15) as r:
                body=r.read()
                if path=="/":
                    check(b"OpsBridge" in body,"Front end missing")
                elif path=="/healthz":
                    check(json.loads(body)["status"]=="UP","Unhealthy")
                else:
                    data=json.loads(body)
                    check(not data["demo"] and data["csrf"] and data["user"] is None, "Unexpected session mode")
                    check("secure" in r.headers["Set-Cookie"].lower(),"Missing secure cookie")
                print(path, "verified", r.status)


def main():
    p=argparse.ArgumentParser()
    p.add_argument("--state",type=Path,default=ROOT/"runtime")
    c=p.add_subparsers(dest="action",required=True)
    a=c.add_parser("init")
    a.add_argument("--project",default="opsbridge_live")
    a.add_argument("--listen",default="127.0.0.1")
    a.add_argument("--port",type=int,default=18443)
    a.add_argument("--grafana-port",type=int,default=18300)
    a.add_argument("--local-tls",action="store_true")
    a.add_argument("--isolated",action="store_true",help="Disable scheduled jobs for staging")
    a.add_argument("--lab-subnet",help="Use an available 10.x.y.0/24 for isolated local staging")
    a.add_argument("--cert",type=Path)
    a.add_argument("--key",type=Path)
    for action in ("online","pack"):
        a=c.add_parser(action)
        a.add_argument("jar",type=Path)
        a.add_argument("--monitor",action="store_true")
        if action=="pack":
            a.add_argument("output",type=Path)
        else:
            a.add_argument("--from-backup",type=Path)
    a=c.add_parser("offline")
    a.add_argument("index_sha256")
    a.add_argument("--from-backup",type=Path)
    c.add_parser("preflight")
    c.add_parser("up")
    c.add_parser("stop")
    c.add_parser("verify").add_argument("--host",default="127.0.0.1")
    c.add_parser("status")
    c.add_parser("backup").add_argument("output",type=Path)
    c.add_parser("restore-check").add_argument("backup",type=Path)
    c.add_parser("compare").add_argument("backup",type=Path)
    args=p.parse_args()
    state=args.state.resolve()
    if args.action=="init":
        return init(state,args)
    if args.action=="pack":
        return offline_pack(args.output,args.jar,args.monitor)
    if args.action in ("online","offline"):
        check((state/"config.json").exists(), "Run init first")
        lock=build(args.jar,args.monitor) if args.action=="online" else offline_load(args.index_sha256)
        release=state/"installed.json"
        if args.from_backup:
            import recovery
            check(not release.exists(), "Restore requires a fresh target")
            d=Deployment(state,lock)
            recovery.stage(d,args.from_backup)
            dump(release,lock)
            return d.up()
        if release.exists():
            check(read(release)==lock,"Existing release differs. Stage the new release separately.")
        else:
            dump(release,lock)
        return Deployment(state,lock).up()
    d=Deployment(state,read(state/"installed.json"))
    if args.action=="up":
        d.up()
    elif args.action=="stop":
        d.dc("stop")
    elif args.action=="status":
        d.dc("ps")
    elif args.action=="preflight":
        d.preflight()
    elif args.action=="verify":
        d.verify(args.host)
    else:
        import recovery
        recovery.execute(d,args)


if __name__=="__main__":
    os.umask(0o077)
    try:
        main()
    except (subprocess.CalledProcessError,OSError,ValueError,KeyError) as e:
        sys.exit(f"Delivery failed: {e}")
