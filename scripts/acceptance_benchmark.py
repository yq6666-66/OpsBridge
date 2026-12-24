"""Three fresh Windows / MySQL demo instances. This never connects to an existing app.

python -X utf8 scripts/acceptance_benchmark.py --jar <jar> --isolated
Requires requests, local Docker Compose services from deploy/compose.yaml and Java 21.
The new synthetic databases and each run's raw evidence remain available for review.
"""
import argparse
import ctypes as C
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import hashlib
import json
import math
import os
from pathlib import Path
import platform
import socket
import subprocess
import sys
from threading import Barrier, Event, Thread
import time
from uuid import uuid4

import requests
from import_smoke import execute as verify_imports
from smoke import require


ROOT = Path(__file__).resolve().parents[1]
STEPS = (1, 2, 4)
N = 24
POINTS = [("T-01","水温","℃",25), ("Q-01","流量","m³/h",55),
          ("O-01","溶解氧","mg/L",9), ("L-01","水位","cm",130)]


def now():
    return datetime.now(timezone.utc).isoformat()


def run(args, **kwargs):
    return subprocess.run(args, cwd=ROOT, check=True, capture_output=True, text=True,
                          encoding="utf-8", creationflags=subprocess.CREATE_NO_WINDOW, **kwargs).stdout


def fresh_database():
    # No IF NOT EXISTS: a collision must abort before the application starts.
    name = "opsbench" + uuid4().hex[:16]
    sql = f"CREATE DATABASE {name} CHARACTER SET utf8mb4; GRANT ALL PRIVILEGES ON {name}.* TO 'opsbridge'@'%';"
    run(["docker","compose","-f","deploy/compose.yaml","exec","-T","mysql","sh","-c",
         'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot'],input=sql, timeout=40)
    return name


def resources(process, stop, rows):
    # Java process only. CPU time counts all threads, working set is sampled.
    class Memory(C.Structure):
        _fields_ = [("cb",C.c_uint32),("faults",C.c_uint32),("peak",C.c_size_t),
                    ("working",C.c_size_t),("other",C.c_size_t*6)]
    handle = C.c_void_p(int(process._handle))
    start = time.perf_counter()
    while process.poll() is None:
        m = Memory()
        t = (C.c_ulonglong*4)()
        m.cb = C.sizeof(m)
        success = C.windll.psapi.GetProcessMemoryInfo(handle,C.byref(m),m.cb)
        success = success and C.windll.kernel32.GetProcessTimes(handle,*[C.byref(t,8*i) for i in range(4)])
        if not success:
            return
        rows.append([round(time.perf_counter()-start,3),round(m.working/(1024**2),2),round((t[2]+t[3])/1e7,4)])
        if stop.wait(0.25):
            return


def session(api,name):
    s = requests.Session()
    s.trust_env = False
    info = s.get(api+"/session",timeout=12).json()
    require(info["demo"], "仅限演示模式")
    s.post(api+"/login", data=dict(username=name,password="local-demo"),
           headers={"X-CSRF-TOKEN":info["csrf"]},timeout=15).raise_for_status()
    info = s.get(api+"/session",timeout=12).json()
    require(info["user"]["username"]==name, "登录身份不符")
    s.headers["X-CSRF-TOKEN"]=info["csrf"]
    return s


def summary(kind,n,samples,seconds):
    ms = sorted(samples)
    return dict(kind=kind,parallel=n,total=len(ms),errors=0,elapsedMs=round(seconds*1000),
                rps=round(len(ms)/seconds,2),p50Ms=ms[math.ceil(len(ms)*.5)-1],
                p95Ms=ms[math.ceil(len(ms)*.95)-1],maximumMs=max(ms),samplesMs=ms)


def monitor(api):
    clients = [session(api,"chief") for _ in POINTS]
    source = clients[0].get(api+"/monitor",timeout=12).json()
    require(source["mqtt"]=="未启用" and all(p["sampledAt"] is None for p in source["points"]),
            "需要未启用采集的空白测点")
    anchor = source["now"] - 60*60*1000
    counters = [0]*len(clients)
    results = []
    for n in STEPS:
        barrier = Barrier(n, timeout=15)
        def worker(i):
            code,metric,unit,value = POINTS[i]
            times = []
            barrier.wait()
            start = time.perf_counter()
            for _ in range(N//n):
                index = counters[i]
                sampled = datetime.fromtimestamp((anchor+index*60000)/1000,timezone.utc)
                body = dict(messageId=f"bench-{i}-{index}",sampledAt=sampled.isoformat(timespec="milliseconds"),
                            metric=metric,unit=unit,value=value)
                t = time.perf_counter()
                r = clients[i].post(api+"/monitor/"+code+"/samples",json=body,timeout=20)
                r.raise_for_status()
                require(r.json()["result"]=="已采纳","有效读数未应用")
                times.append(round(1000*(time.perf_counter()-t),2))
                counters[i] += 1
            return start,time.perf_counter(),times
        with ThreadPoolExecutor(n) as pool:
            runs = list(pool.map(worker,range(n)))
        results.append(summary("monitor",n,[x for _,_,ms in runs for x in ms],
                               max(r[1] for r in runs)-min(r[0] for r in runs)))
    for i,(code,*_) in enumerate(POINTS):
        history=clients[i].get(api+"/monitor/"+code+"/history",timeout=15).json()["samples"]
        require(len(history)==counters[i] and all(r["applied"] for r in history),"测点记录核对失败")
    require(not clients[0].get(api+"/monitor",timeout=15).json()["alarms"],"正常读数触发告警")
    return results,counters


def upload(api):
    admin = session(api,"admin")
    mapping = api+"/implementation/mapping"
    headers = admin.get(mapping,timeout=12).json()
    def commit(kind,rows):
        t = time.perf_counter()
        ready = admin.post(mapping,json=dict(type=kind,sourceHeaders=headers[kind],rows=rows),timeout=40)
        ready.raise_for_status()
        preview = ready.json()
        require(preview["status"]=="READY" and preview["rowCount"]==len(rows),"成功批次预检失败")
        start = time.perf_counter()
        route = api+"/imports/"+preview["batchId"]+"/commit"
        result = admin.post(route,json=dict(version=preview["version"]),timeout=40)
        result.raise_for_status()
        saved=result.json()
        require(saved["status"]=="COMMITTED" and saved["rowCount"]==len(rows)
                and len(saved["voucherNos"])==1,"成功提交行数或凭证不符")
        finish = time.perf_counter()
        return (round((start-t)*1000,2),round((finish-start)*1000,2),saved["voucherNos"][0])
    codes = [f"RCB-{i:04d}" for i in range(10*N)]
    seed=commit("PART",[[code,"轴承","传动件","6205","件"] for code in codes])
    batches=[]
    for offset in range(0,len(codes),10):
        lines=[["WH01","A01",c,"3","13.00","1","2026-12-20"] for c in codes[offset:offset+10]]
        batches.append(commit("OPENING",lines))
    vouchers={item[2] for item in batches}
    workspace=session(api,"store").get(api+"/workspace",timeout=30).json()
    stock={r["partCode"]:r["qty"] for r in workspace["stock"] if r["partCode"] in codes}
    ledger=[r for r in workspace["ledger"] if r["voucher"] in vouchers]
    require(len(vouchers)==N and stock==dict.fromkeys(codes,3) and len(ledger)==len(codes)
            and {r["partCode"] for r in ledger}==set(codes)
            and all(r["price"]==13 and r["delta"]==3 for r in ledger),"入账与流水不一致")
    return [summary(label,1,[item[i] for item in batches],sum(item[i] for item in batches)/1000)
            for i,label in enumerate(("openingPreview","openingCommit"))],dict(
                rowsPerBatch=10,batches=N,seedPartTimings=seed[:2],stockRows=len(stock),quantity=sum(stock.values()),
                ledgerAmount=sum(row["price"]*row["delta"] for row in ledger),vouchers=sorted(vouchers))


def exercise(port):
    api=f"http://127.0.0.1:{port}/api/v1"
    prepared=verify_imports(port)
    raw=run([sys.executable,"-X","utf8","scripts/benchmark.py","--isolated","--port",str(port)],timeout=420)
    standard=json.loads(raw)
    after=session(api,"patrol").get(api+"/workspace",timeout=30).json()["orders"]
    new=[r for r in after if r["description"]=="合成性能样本"]
    require(len(after)-standard["initialOrders"]==72 and len({r["no"] for r in new})==72,"落单数与提交数不同")
    sensors,counts=monitor(api)
    success,opening=upload(api)
    standard["results"].extend(sensors+success)
    return dict(standard,preparation=prepared,newOrders=len(new),readings=counts,alarms=0,opening=opening)


def measure(jar,java,port,folder,password):
    with socket.socket() as check:
        check.bind(("127.0.0.1",port))
    db=fresh_database()
    print(f"{now()} {db} port {port}",flush=True)
    env={k:v for k,v in os.environ.items() if not k.upper().startswith(("OPS_","SPRING_","SERVER_","MANAGEMENT_","MQTT_"))}
    env.update(OPS_DATABASE=db,OPS_PORT=str(port),OPS_DB_PASSWORD=password,OPS_DEMO="true",OPS_SEED="true",
               OPS_JOBS="false",OPS_CACHE="true")
    with (folder/f"{port}.log").open("xb") as log:
        process=subprocess.Popen([str(java),"-Xmx512m","-jar",str(jar)],cwd=folder,env=env,stdout=log,
                                 stderr=subprocess.STDOUT,creationflags=subprocess.CREATE_NO_WINDOW)
        stop=Event()
        try:
            deadline=time.monotonic()+120
            with requests.Session() as client:
                client.trust_env=False
                while process.poll() is None and time.monotonic()<deadline:
                    try:
                        r=client.get(f"http://127.0.0.1:{port}/actuator/health",timeout=4)
                        if r.ok and r.json()["status"]=="UP":
                            break
                    except requests.RequestException:
                        pass
                    time.sleep(1)
                else:
                    raise RuntimeError("应用未就绪，请核对本批独立日志")
            samples=[]
            thread=Thread(target=resources,args=(process,stop,samples),daemon=True)
            thread.start()
            start=now()
            result=exercise(port)
            stop.set()
            thread.join()
            require(len(samples)>1,"资源采样不可用")
            spikes=[100*(b[2]-a[2])/(b[0]-a[0]) for a,b in zip(samples,samples[1:]) if b[0]>a[0]]
            result.update(start=start,end=now(),database=db,port=port,resourceSamples=samples,
                          peakWorkingSetMiB=max(row[1] for row in samples),cpuSeconds=round(samples[-1][2]-samples[0][2],3),
                          peakCpuCores=round(max(spikes)/100,2))
            return result
        finally:
            stop.set()
            if process.poll() is None:
                process.terminate()
                process.wait(timeout=15)


def main():
    parser=argparse.ArgumentParser()
    parser.add_argument("--jar",required=True,type=Path)
    parser.add_argument("--isolated",required=True,action="store_true")
    args=parser.parse_args()
    require(platform.system()=="Windows","此复现脚本采样 Windows Java 进程")
    java=Path(os.environ["LOCALAPPDATA"])/"OpsBridge"/"jdk"/"bin"/"java.exe"
    require(java.is_file() and args.jar.is_file(),"需要本地 JDK 和构建包")
    password=next(s.split("=",1)[1] for s in (ROOT/"deploy"/".env").read_text(encoding="utf-8-sig").splitlines()
                  if s.startswith("OPS_DB_PASSWORD="))
    folder=ROOT/"runtime"/("d08-"+uuid4().hex[:12])
    folder.mkdir(parents=True,exist_ok=False)
    print(folder,flush=True)
    jar=args.jar.resolve()
    digest=hashlib.sha256(jar.read_bytes()).hexdigest()
    report=dict(sha256=digest,system=platform.platform(),logicalProcessors=os.cpu_count(),
                java=run([str(java),"--version"]).splitlines()[0],javaHeapMiB=512,
                resourceColumns=["elapsedSeconds","workingSetMiB","cpuSeconds"],runs=[])
    for port in range(18131,18134):
        require(hashlib.sha256(jar.read_bytes()).hexdigest()==digest,"候选构建发生变化，请重新测试")
        result=measure(jar,java,port,folder,password)
        report["runs"].append(result)
        (folder/f"batch-{port}.json").write_text(json.dumps(result,ensure_ascii=False,indent=2),encoding="utf-8")
        print([(r["kind"],r["parallel"],r["p95Ms"]) for r in result["results"]],flush=True)
    require(len({(r["devices"],r["initialOrders"]) for r in report["runs"]})==1,"初始数据规模不一致")
    (folder/"benchmark.json").write_text(json.dumps(report,ensure_ascii=False,indent=2),encoding="utf-8")


if __name__=="__main__":
    main()
