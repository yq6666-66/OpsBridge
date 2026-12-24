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
        east="stock_east_bin" in expected
        if east:
            check(accounting and {"stock_transit","transit_event","purchase_request","purchase_event"}<=expected.keys(),
                  "Incomplete multi-warehouse schema")
        if accounting:
            east_bins=" UNION ALL SELECT 'WH03',part_code,SUM(qty) FROM stock_east_bin GROUP BY part_code " if east else ""
            sql+=f"""
            SELECT COUNT(*) FROM stock_book b
            LEFT JOIN (
                SELECT warehouse,part_code,SUM(delta) qty,SUM(amount) cost FROM stock_movement
                GROUP BY warehouse,part_code
            ) m ON b.warehouse=m.warehouse AND b.part_code=m.part_code
            LEFT JOIN (
                SELECT 'WH01' warehouse,part_code,SUM(qty) qty FROM stock GROUP BY part_code
                UNION ALL
                SELECT 'WH02',part_code,SUM(qty) FROM stock_aux_bin GROUP BY part_code
                {east_bins}
            ) p ON b.warehouse=p.warehouse AND b.part_code=p.part_code
            WHERE b.qty<>COALESCE(m.qty,0) OR b.amount<>COALESCE(m.cost,0) OR b.qty<>COALESCE(p.qty,0);
            SELECT COUNT(*) FROM stock_movement m LEFT JOIN stock_book b
            ON m.warehouse=b.warehouse AND m.part_code=b.part_code WHERE b.part_code IS NULL;
            SELECT COUNT(*) FROM stock_aux_bin a LEFT JOIN stock_book b
            ON b.warehouse='WH02' AND b.part_code=a.part_code WHERE b.part_code IS NULL AND a.qty<>0;
            SELECT COUNT(*) FROM stock s LEFT JOIN stock_book b
            ON b.warehouse='WH01' AND b.part_code=s.part_code WHERE b.part_code IS NULL AND s.qty<>0;"""
        checks={}
        if east:
            checks["east_bin_without_book"]="""
                SELECT COUNT(*) FROM stock_east_bin a LEFT JOIN stock_book b
                ON b.warehouse='WH03' AND b.part_code=a.part_code WHERE b.part_code IS NULL AND a.qty<>0"""
            checks["transit_totals"]="""
                SELECT COUNT(*) FROM stock_transit t LEFT JOIN (
                  SELECT transfer_id,COUNT(*) entries,MAX(version) latest,
                    SUM(IF(action='发货',qty,0)) sent,SUM(IF(action='发货',amount,0)) shipped,
                    SUM(IF(action IN ('签收','补收'),qty,0)) arrived,
                    SUM(IF(action IN ('签收','补收'),amount,0)) credited,
                    SUM(IF(action IN ('退回','核销'),qty,0)) closed_qty,
                    SUM(IF(action IN ('退回','核销'),amount,0)) closed_value
                  FROM transit_event GROUP BY transfer_id
                ) e ON e.transfer_id=t.id
                WHERE e.transfer_id IS NULL OR e.entries<>t.version OR e.latest<>t.version
                  OR e.sent<>IF(t.ship_voucher IS NULL,0,t.qty) OR e.shipped<>t.amount
                  OR e.arrived<>t.received OR e.credited<>t.received_amount
                  OR (t.status='已签收' AND (t.qty<>t.received OR t.amount<>t.received_amount))
                  OR (t.status IN ('在途','差异待查') AND (t.qty<=t.received OR t.ship_voucher IS NULL))
                  OR e.closed_qty<>IF(t.status IN ('已退回','已核销'),t.qty-t.received,0)
                  OR e.closed_value<>IF(t.status IN ('已退回','已核销'),t.amount-t.received_amount,0)"""
            checks["transit_vouchers"]="""
                SELECT COUNT(*) FROM transit_event e JOIN stock_transit t ON t.id=e.transfer_id
                LEFT JOIN stock_movement m ON m.voucher=e.voucher AND m.part_code=t.part_code
                  AND m.warehouse=IF(e.action IN ('发货','退回'),t.source,t.target)
                  AND m.bin=IF(e.action IN ('发货','退回'),t.from_bin,t.to_bin)
                WHERE e.action IN ('发货','签收','补收','退回') AND e.qty>0 AND (
                  m.id IS NULL OR m.delta<>IF(e.action='发货',-e.qty,e.qty)
                  OR m.amount<>IF(e.action='发货',-e.amount,e.amount))"""
            checks["purchase_totals"]="""
                SELECT COUNT(*) FROM purchase_request p LEFT JOIN (
                  SELECT purchase_id,COUNT(*) entries,SUM(IF(action='收货',qty,0)) arrived
                  FROM purchase_event GROUP BY purchase_id
                ) e ON e.purchase_id=p.id
                WHERE e.purchase_id IS NULL OR e.entries<>p.version OR e.arrived<>p.received"""
            checks["purchase_vouchers"]="""
                SELECT COUNT(*) FROM purchase_event e JOIN purchase_request p ON p.id=e.purchase_id
                JOIN stock_supplier s ON s.id=p.supplier_id
                LEFT JOIN stock_movement m ON m.voucher=e.voucher AND m.warehouse=p.warehouse
                  AND m.part_code=s.part_code AND m.bin=p.bin
                WHERE e.action='收货' AND (m.id IS NULL OR m.delta<>e.qty OR m.amount<>p.price*e.qty)"""
        if "asset_image" in expected:
            checks["asset_digest"]="SELECT COUNT(*) FROM asset_image WHERE SHA2(content,256)<>digest"
        if "org_post" in expected:
            checks["employee_post"]="""
                SELECT COUNT(*) FROM staff s LEFT JOIN org_post p ON s.post_id=p.id
                WHERE s.post_id IS NOT NULL AND p.id IS NULL"""
        if "deployment_issue_event" in expected:
            checks["deployment_history"]="""
                SELECT COUNT(*) FROM deployment_issue i LEFT JOIN deployment_issue_event e
                ON i.id=e.issue_id AND i.version=e.version AND i.state=e.state WHERE e.issue_id IS NULL"""
        if "knowledge_manual" in expected:
            checks["knowledge_revision"]="""
                SELECT COUNT(*) FROM knowledge_manual m LEFT JOIN knowledge_revision r
                ON m.id=r.manual_id AND m.latest=r.revision WHERE r.manual_id IS NULL"""
        if "order_policy" in expected:
            checks["work_policy"]="""
                SELECT COUNT(*) FROM work_order w LEFT JOIN order_policy p
                ON w.policy_version=p.revision WHERE p.revision IS NULL"""
        if "alarm_pair_run" in expected:
            checks["alarm_pair_links"]="""
                SELECT COUNT(*) FROM alarm_pair_run r
                LEFT JOIN monitor_alarm a ON a.id=r.first_alarm
                LEFT JOIN monitor_alarm b ON b.id=r.second_alarm
                LEFT JOIN work_order w ON w.no=r.order_no
                WHERE a.id IS NULL OR b.id IS NULL OR w.id IS NULL"""
        if "bridge_outbox" in expected and "simulated_receipt" in expected:
            checks["missing_receipt"]="""
                SELECT COUNT(*) FROM bridge_outbox b LEFT JOIN simulated_receipt r
                ON b.target=r.target AND b.event_key=r.event_key AND b.receipt=r.receipt
                WHERE b.state='已确认' AND r.receipt IS NULL"""
        sql+="".join("\n"+statement+";" for statement in checks.values())
        if east:
            sql+="""
                SELECT COALESCE(SUM(qty-received),0),COALESCE(SUM(amount-received_amount),0),
                  COALESCE(SUM(IF(status='差异待查',qty-received,0)),0)
                FROM stock_transit WHERE status IN ('在途','差异待查');
                SELECT COALESCE(SUM(qty),0),COALESCE(SUM(amount),0) FROM stock_book WHERE warehouse='WH03';"""
        rows=cmd("docker","exec","-i",target,"sh","-ec",MYSQL,input=sql.encode(),output=True).splitlines()
        end=9 if accounting else 5
        check(len(rows)==end+len(checks)+(2 if east else 0),"Unexpected reconciliation result count")
        check(rows[2:end]==["0"]*(end-2),"Import file, posted quantity or valuation mismatch. Check for unposted opening batches.")
        errors={key:int(value) for key,value in zip(checks,rows[end:])}
        check(not any(errors.values()),"Reconciliation failed: "+json.dumps(errors))
        extra={}
        if east:
            units,amount,frozen=rows[-2].split()
            qty,cost=rows[-1].split()
            extra=dict(transit_units=int(units),transit_amount=amount,frozen_within_transit=int(frozen),
                       east_units=int(qty),east_amount=cost)
        print(json.dumps({"verified_at":now(),"backup_start":meta["start_utc"],
                          "verified_tables":len(expected),"orders":int(rows[0]),
                          "stock_rows_and_units":list(map(int,rows[1].split())),
                          "mismatched_import_files":0,"mismatched_inventory":0,
                          "two_warehouse_valuation_checked":accounting,"east_warehouse_checked":east,
                          "additional_mismatches":errors,**extra,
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
