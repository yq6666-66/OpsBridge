"""Rehearse the candidate on synthetic, loopback-only Compose projects. Never use a live state."""
import argparse
import datetime as dt
import json
import os
from pathlib import Path
import subprocess
import sys
import time

from ops import ROOT, check, dump, read, sha

PROJECT_SUFFIX = {"offline":"", "online":"_online", "replay":"_replay"}


def run():
    p=argparse.ArgumentParser()
    p.add_argument("mode",choices=("offline","online","replay","return-to-source"))
    p.add_argument("--root",type=Path,required=True)
    p.add_argument("--jar",type=Path)
    p.add_argument("--trusted-index")
    p.add_argument("--trusted-backup")
    args=p.parse_args()
    root=args.root.resolve()
    backup=root/"backup"
    mode=args.mode
    phase="offline" if mode=="return-to-source" else mode
    state=root/phase
    evidence=root/(mode+"-result.json")
    check(not evidence.exists(),"Retain prior results. Use fresh states for a new rehearsal.")
    cfg=read(state/"config.json")
    base="opsbridge_delivery_test_v3"
    for series in ("b","b_lab"):
        if cfg["OB_PROJECT"]==base+series+PROJECT_SUFFIX[phase]:
            base+=series
            break
    check(cfg["OB_PROJECT"]==base+PROJECT_SUFFIX[phase] and cfg["OB_LISTEN"]=="127.0.0.1"
          and cfg["OB_JOBS"]=="false" and not cfg.get("OB_CONNECTOR_NETWORK"),
          "Use only local isolated test states")
    env={**os.environ,"PYTHONUTF8":"1"}
    if mode in ("replay","return-to-source"):
        check(args.trusted_backup==sha(backup/"manifest.json"),"Supply the original backup digest")
        check(read(backup/"manifest.json")["project"]==base,"Wrong source project")
        env["OPS_BACKUP_SHA256"]=args.trusted_backup
    if mode!="return-to-source":
        check(not (state/"installed.json").exists() and not (state/"test-credentials.json").exists(),
              "Do not initialize or overwrite an existing installation")
    if mode in ("offline","replay"):
        check(args.trusted_index==sha(ROOT/"checksums.json"),"Wrong package digest")
    if mode=="offline":
        check(not backup.exists(),"Use a fresh backup directory")
    if mode=="online":
        check(args.jar is not None and args.jar.is_file(),"Provide the candidate jar")
    begin=time.monotonic()
    stats={"project":cfg["OB_PROJECT"],"mode":mode,"started_utc":dt.datetime.now(dt.timezone.utc).isoformat()}
    def call(script,*params,expected_error=None):
        proc=subprocess.run([sys.executable,ROOT/script,*params],env=env,text=True,encoding="utf8",
                            stdout=subprocess.PIPE,stderr=subprocess.STDOUT,errors="replace")
        if expected_error:
            check(proc.returncode!=0 and expected_error in proc.stdout,"Expected guard did not reject the operation")
            return
        if proc.returncode:
            print(proc.stdout[-2000:],file=sys.stderr)
            raise SystemExit(f"{script} failed at {mode}; preserve this isolated state for diagnosis")
        return proc.stdout.strip()
    def ops(*params,**kw):
        return call("ops.py","--state",state,*params,**kw)
    if mode=="offline":
        ops("offline","0"*64,expected_error="Package index checksum mismatch")
        stats["invalid_index_rejected"]=True
        ops("offline",args.trusted_index)
    if mode=="online":
        ops("online",args.jar.resolve())
    if mode=="replay":
        ops("offline",args.trusted_index,"--from-backup",backup)
        # The accounts belong to the restored disposable database, not to the target bootstrap.
        dump(state/"test-credentials.json", read(root/"offline"/"test-credentials.json"))
    if mode=="return-to-source":
        check(read(state/"installed.json")==read(backup/"installed.json"),"Original application does not match backup")
        ops("up")
        stats["comparison"]=json.loads(ops("compare",backup))
    stats["verify"]=ops("verify").splitlines()
    stats["ready_seconds"]=round(time.monotonic()-begin,2)
    stats["jar_sha256"]=read(state/"installed.json")["jar_sha256"]
    switches=["--new-isolated-run"] if mode in ("offline","online") else []
    stats["acceptance"]=json.loads(call("acceptance.py",state,"--v3",*switches))
    if mode=="offline":
        ops("backup",backup)
        manifest=read(backup/"manifest.json")
        stats["backup_sha256"]=sha(backup/"manifest.json")
        env["OPS_BACKUP_SHA256"]="0"*64
        ops("restore-check",backup,expected_error="Supply the original manifest hash")
        stats["invalid_backup_digest_rejected"]=True
        env["OPS_BACKUP_SHA256"]=stats["backup_sha256"]
        stats["comparison"]=json.loads(ops("compare",backup))
        proof=json.loads(ops("restore-check",backup))
        check((proof["transit_units"],proof["frozen_within_transit"],proof["east_units"])==(2,2,8)
              and proof["transit_amount"]=="26.00" and proof["east_amount"]=="104.00","Short receipt mismatch")
        stats["restoration"]=proof
        stats["tables"]=len(manifest["tables"])
    ops("stop")
    stats["total_seconds"]=round(time.monotonic()-begin,2)
    dump(evidence,stats)
    print(json.dumps(stats,ensure_ascii=False,indent=2))


if __name__=="__main__":
    os.umask(0o077)
    run()
