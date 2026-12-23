"""Offline verification using a fresh, non-networked MySQL container.

Only the verify container created in this invocation is stopped by this module.
The running OpsBridge database receives SELECT and mysqldump only.
"""
import datetime
import gzip
import hashlib
import json
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import tempfile
import time
from collections import defaultdict
import os

from ops import check, cmd, dump, image_id, read, sha, ROOT

LOGIN = 'MYSQL_PWD="$MYSQL_PASSWORD"'
MYSQL = LOGIN + ' mysql -uopsbridge --default-character-set=utf8mb4 -N -B opsbridge'
DUMP = (LOGIN + ' mysqldump -uopsbridge --single-transaction --skip-lock-tables --no-tablespaces '
        '--default-character-set=utf8mb4 --hex-blob --skip-comments --skip-extended-insert '
        '--skip-add-locks --set-gtid-purged=OFF --order-by-primary opsbridge')
BASE_CONFIG = ("compose.yaml", "gateway.conf", "prometheus.yml", "datasource.yml")
CONFIG = BASE_CONFIG + ("connectors.yaml",)


def now():
    return datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="seconds")


def snapshot(container, path):
    # A single consistent InnoDB read includes source workbooks and row-level audit data.
    with path.open("xb") as raw, gzip.GzipFile(fileobj=raw, mode="wb") as compressed:
        with subprocess.Popen(["docker","exec",container,"sh","-ec",DUMP],stdout=subprocess.PIPE) as proc:
            shutil.copyfileobj(proc.stdout,compressed,1 << 20)
            check(proc.wait()==0, "Dump failed. Discard the incomplete staging directory.")


def index(path):
    # Check each table's schema and row multiset independently of insertion order.
    schemas, data = {}, defaultdict(list)
    with gzip.open(path,"rb") as f:
        for line in f:
            table=re.match(rb"CREATE TABLE `([a-zA-Z0-9_]+)`",line)
            if table:
                name=table[1].decode()
                ddl=[line]
                for part in f:
                    ddl.append(part)
                    if part.startswith(b")"):
                        break
                schemas[name]=hashlib.sha256(b"".join(ddl)).hexdigest()
            row=re.match(rb"INSERT INTO `([a-zA-Z0-9_]+)` VALUES ",line)
            if row:
                data[row[1].decode()].append(hashlib.sha256(line).digest())
    check({"work_order","staff","device","stock","stock_ledger","import_batch"} <= schemas.keys(),
          "Missing required tables in dump")
    return {name:{"schema":digest, "rows":len(data[name]),
                  "content":hashlib.sha256(b"".join(sorted(data[name]))).hexdigest()}
            for name,digest in schemas.items()}


def live_database(d):
    container=d.dc("ps","-q","database",output=True)
    check(re.fullmatch(r"[a-f0-9]{12,64}",container), "Expected one running database")
    return container


def backup(d, dest):
    check(not dest.exists(),"Choose a new backup directory")
    src=live_database(d)
    dest.mkdir(mode=0o700,parents=True)
    sql=dest/"opsbridge.sql.gz"
    meta={"project":d.project, "start_utc":now(), "platform":d.lock["platform"],
          "jar":d.lock["jar_sha256"],"db_image":d.lock["images"]["database"]["id"],
          "running_api_image":cmd("docker","inspect",d.dc("ps","-q","api",output=True),
                                  "--format","{{.Image}}",output=True)}
    check(meta["running_api_image"]==d.lock["images"]["api"]["id"], "Running app differs from manifest")
    snapshot(src,sql)
    meta["dump_end_utc"]=now()
    meta["tables"]=index(sql)
    for name in CONFIG:
        shutil.copyfile(ROOT/name,dest/name)
    shutil.copyfile(d.state/"installed.json",dest/"installed.json")
    meta["checksums"]={p.name:sha(p) for p in dest.iterdir()}
    dump(dest/"manifest.json",meta)
    print("Record separately:", sha(dest/"manifest.json"))
    print("Tables:",len(meta["tables"]),"Rows:",sum(t["rows"] for t in meta["tables"].values()))


def checked(d, directory):
    manifest=directory/"manifest.json"
    trusted=os.environ.get("OPS_BACKUP_SHA256")
    check(trusted and trusted==sha(manifest),"Supply the original manifest hash via OPS_BACKUP_SHA256")
    meta=read(manifest)
    check(meta["platform"]==d.lock["platform"],"Incompatible platform")
    for name in (*BASE_CONFIG,"opsbridge.sql.gz","installed.json"):
        check(sha(directory/name)==meta["checksums"][name],f"Checksum mismatch: {name}")
    if "connectors.yaml" in meta["checksums"]:
        check(sha(directory/"connectors.yaml")==meta["checksums"]["connectors.yaml"],"Connector checksum mismatch")
    check(meta["tables"]==index(directory/"opsbridge.sql.gz"),"Bad table manifest")
    return meta


def compare(d,directory,meta):
    src=live_database(d)
    with tempfile.TemporaryDirectory(dir=d.state) as t:
        sql=Path(t)/"live.sql.gz"
        snapshot(src,sql)
        current=index(sql)
    delta={key:{"snapshot":meta["tables"].get(key,{}).get("rows"),
                "current":current.get(key,{}).get("rows")}
           for key in set(meta["tables"])|set(current) if meta["tables"].get(key)!=current.get(key)}
    configs=[n for n in CONFIG if n not in meta["checksums"] or sha(ROOT/n)!=sha(directory/n)]
    print(json.dumps({"since":meta["start_utc"],"changed_tables":delta,
                      "changed_config":configs},indent=2))
    check(not delta and not configs,"Data or configuration changed. Reconcile differences before switching.")


def stage(d,directory):
    """Load an authenticated dump before starting any application in an unused project."""
    from ops import empty_project
    meta=checked(d,directory)
    check(d.project!=meta["project"] and d.cfg["OB_LISTEN"]=="127.0.0.1" and d.cfg["OB_JOBS"]=="false",
          "Staging requires a different project, loopback binding and init --isolated")
    check(d.lock["images"]["database"]["id"]==meta["db_image"],"Use the original MySQL image")
    empty_project(d.project)
    d.preflight()
    d.dc("up","-d","--no-build","--pull","never","--wait","--wait-timeout","300","database")
    target=live_database(d)
    count=cmd("docker","exec",target,"sh","-ec",MYSQL+
              ''' -e "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()"''',
              output=True)
    check(count=="0","Refusing to overwrite a nonempty database")
    load_copy(d,directory,meta,target)
    print("Restored original table structure and contents before migration:",len(meta["tables"]))


def load_copy(d,directory,meta,target):
    with gzip.open(directory/"opsbridge.sql.gz","rb") as f:
        with subprocess.Popen(["docker","exec","-i",target,"sh","-ec",MYSQL],stdin=subprocess.PIPE) as proc:
            shutil.copyfileobj(f,proc.stdin,1 << 20)
            proc.stdin.close()
            check(proc.wait()==0,"Isolated SQL import failed")
    with tempfile.TemporaryDirectory(dir=d.state) as tmp:
        copy=Path(tmp)/"restored.sql.gz"
        snapshot(target,copy)
        restored=index(copy)
    expected=meta["tables"]
    differences=sorted(t for t in set(expected)|set(restored) if expected.get(t)!=restored.get(t))
    check(not differences,"Mismatch in isolated tables: "+", ".join(differences))


def restore(d,directory,meta,start):
    db_image=meta["db_image"]
    check(image_id(db_image)==db_image,"Original database image required")
    # No connection to the live network, no application jobs and no published ports.
    config={**os.environ,"MYSQL_ROOT_PASSWORD":secrets.token_urlsafe(32),"MYSQL_PASSWORD":secrets.token_urlsafe(32)}
    target=cmd("docker","run","--rm","--network","none","--detach",
               "--label","opsbridge.restore="+d.project,
               "--name",d.project+"_verify_"+secrets.token_hex(5),
               "-e","MYSQL_DATABASE=opsbridge","-e","MYSQL_USER=opsbridge",
               "-e","MYSQL_ROOT_PASSWORD","-e","MYSQL_PASSWORD",db_image,env=config,output=True)
    check(re.fullmatch(r"[a-f0-9]{64}",target),"Missing container ID")
    try:
        for _ in range(120):
            if not subprocess.run(["docker","exec",target,"sh","-ec",
                                   MYSQL+' --protocol=tcp -h127.0.0.1 -e "SELECT 1"'],
                                   stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL).returncode:
                break
            time.sleep(2)
        else:
            raise SystemExit("Isolated DB did not become ready")
        load_copy(d,directory,meta,target)
        expected=meta["tables"]
        sql="""SELECT COUNT(*) FROM work_order;
        SELECT COUNT(*),COALESCE(SUM(qty),0) FROM stock;
        SELECT COUNT(*) FROM import_batch WHERE NOT (SHA2(content,256) <=> file_digest);
        SELECT COUNT(*) FROM stock s LEFT JOIN (
        SELECT part_code,bin,SUM(delta) qty FROM stock_ledger GROUP BY part_code,bin
        ) l ON s.part_code=l.part_code AND s.bin=l.bin WHERE s.qty<>COALESCE(l.qty,0);
        SELECT COUNT(*) FROM stock_ledger l LEFT JOIN stock s ON s.part_code=l.part_code AND s.bin=l.bin
        WHERE s.part_code IS NULL;"""
        accounting={"stock_movement","stock_book","stock_aux_bin"}<=expected.keys()
        if accounting:
            sql+="""
            SELECT COUNT(*) FROM stock_book b
            LEFT JOIN (
                SELECT warehouse,part_code,SUM(delta) qty,SUM(amount) cost FROM stock_movement
                GROUP BY warehouse,part_code
            ) m ON b.warehouse=m.warehouse AND b.part_code=m.part_code
            LEFT JOIN (
                SELECT 'WH01' warehouse,part_code,SUM(qty) qty FROM stock GROUP BY part_code
                UNION ALL
                SELECT 'WH02',part_code,SUM(qty) FROM stock_aux_bin GROUP BY part_code
            ) p ON b.warehouse=p.warehouse AND b.part_code=p.part_code
            WHERE b.qty<>COALESCE(m.qty,0) OR b.amount<>COALESCE(m.cost,0) OR b.qty<>COALESCE(p.qty,0);
            SELECT COUNT(*) FROM stock_movement m LEFT JOIN stock_book b
            ON m.warehouse=b.warehouse AND m.part_code=b.part_code WHERE b.part_code IS NULL;
            SELECT COUNT(*) FROM stock_aux_bin a LEFT JOIN stock_book b
            ON b.warehouse='WH02' AND b.part_code=a.part_code WHERE b.part_code IS NULL AND a.qty<>0;
            SELECT COUNT(*) FROM stock s LEFT JOIN stock_book b
            ON b.warehouse='WH01' AND b.part_code=s.part_code WHERE b.part_code IS NULL AND s.qty<>0;"""
        rows=cmd("docker","exec","-i",target,"sh","-ec",MYSQL,input=sql.encode(),output=True).splitlines()
        check(rows[2:]==["0"]*(7 if accounting else 3),
              "Import file, posted quantity or valuation mismatch. Check for unposted opening batches.")
        print(json.dumps({"verified_at":now(),"backup_start":meta["start_utc"],
                          "verified_tables":len(expected),"orders":int(rows[0]),
                          "stock_rows_and_units":list(map(int,rows[1].split())),
                          "mismatched_import_files":0,"mismatched_inventory":0,
                          "two_warehouse_valuation_checked":accounting,
                          "restore_check_seconds":round(time.monotonic()-start,2)},indent=2))
    finally:
        cmd("docker","stop","--time","30",target,stdout=subprocess.DEVNULL)


def execute(d,args):
    start=time.monotonic()
    if args.action=="backup":
        return backup(d,args.output)
    meta=checked(d,args.backup)
    if args.action=="compare":
        return compare(d,args.backup,meta)
    return restore(d,args.backup,meta,start)
