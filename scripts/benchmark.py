"""Local synthetic HTTP sample, after enterprise_smoke.py, not a capacity guarantee."""
import argparse
import json
import math
import platform
import time
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from threading import Barrier
from uuid import uuid4
import requests

p=argparse.ArgumentParser()
p.add_argument("--isolated",required=True,action="store_true")
p.add_argument("--port",type=int,required=True)
api=f"http://127.0.0.1:{p.parse_args().port}/api/v1"

def session(name):
    s=requests.Session()
    s.trust_env=False
    who=s.get(api+"/session",timeout=12).json()
    if not who["demo"]:
        raise RuntimeError("requires isolated demonstration DB")
    s.post(api+"/login",data=dict(username=name,password="local-demo"),
           headers={"X-CSRF-TOKEN":who["csrf"]},timeout=15).raise_for_status()
    s.headers["X-CSRF-TOKEN"]=s.get(api+"/session",timeout=10).json()["csrf"]
    return s

admins=[session("admin") for _ in range(4)]
users=[session("patrol") for _ in range(4)]
source=admins[0].get(api+"/imports/templates/DEVICE?sample=true",timeout=12).content
before=users[0].get(api+"/workspace",timeout=12).json()
def batch(kind,n,total=24):
    barrier=Barrier(n)
    def worker(i):
        s=(admins if kind=="preview" else users)[i]
        def request():
            if kind=="workspace":
                return s.get(api+"/workspace",timeout=20)
            if kind=="preview":
                return s.post(api+"/imports/preview",data=dict(templateType="DEVICE",templateVersion=1),
                    files={"file":("sample.xlsx",source)},timeout=20)
            return s.post(api+"/work-orders",json=dict(deviceCode="P-01",description="合成性能样本",category="其他"),
                     headers={"Idempotency-Key":str(uuid4())},timeout=20)
        barrier.wait()
        start=time.perf_counter()
        times=[]
        for _ in range(total//n):
            t=time.perf_counter()
            ok=False
            try:
                r=request()
                ok=r.ok and ("devices" in r.json() if kind=="workspace" else
                        r.json().get("status")=="INVALID" if kind=="preview" else r.json()["result"].startswith("WO-"))
            except (requests.RequestException, ValueError, KeyError):
                pass
            times.append([round(1000*(time.perf_counter()-t),2),ok])
        return start,time.perf_counter(),times
    with ThreadPoolExecutor(n) as pool:
        rows=list(pool.map(worker,range(n)))
    durations=[item for _,_,records in rows for item in records]
    seconds=max(x[1] for x in rows)-min(x[0] for x in rows)
    ms=sorted(d[0] for d in durations)
    return dict(kind=kind,parallel=n,total=total,errors=sum(not d[1] for d in durations),
          elapsedMs=round(seconds*1000),rps=round(total/seconds,2),p50Ms=ms[math.ceil(total*.5)-1],
          p95Ms=ms[math.ceil(total*.95)-1],maximumMs=max(ms),samplesMs=ms)
results=[batch(k,n) for k in ("workspace","preview","report") for n in (1,2,4)]
print(json.dumps(dict(time=datetime.now(timezone.utc).isoformat(),system=platform.system(),
    devices=len(before["devices"]),initialOrders=len(before["orders"]),results=results),indent=2))
if any(row["errors"] for row in results):raise SystemExit(1)
