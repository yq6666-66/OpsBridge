"""Additional T19 six-stream isolated HTTP replay. Uses new points with historical timestamps."""
from smoke import Client,one,require
import argparse, json
from datetime import datetime,timezone
from uuid import uuid4
parser=argparse.ArgumentParser()
parser.add_argument("--isolated",action="store_true",required=True)
parser.add_argument("--port",type=int,required=True)
api=f"http://127.0.0.1:{parser.parse_args().port}/api/v1"
chief,patrol=Client(api,"chief"),Client(api,"patrol")
prefix="T19-"+uuid4().hex[:6].upper()
cases=[("P-01","流量","m³/h",40,70,38),("T-02","水温","℃",22,26,27),
       ("A-03","溶解氧","mg/L",6,12,4),("F-04","压差","kPa",0,40,45),
       ("L-05","水位","cm",100,160,90),("E-06","电流","A",0,15,18)]
start=chief.call("/monitor")["now"]-720000
out=[]
for idx,(device,metric,unit,low,high,outside) in enumerate(cases,1):
    code=prefix+"-"+str(idx)
    chief.call("/monitor/points",dict(code=code,deviceCode=device,metric=metric,unit=unit,
            x=10*idx,y=65,limits=dict(low=low,high=high,cycles=3,revision=0)))
    normal=(high+low)/2
    sequence=[normal]+[outside]*4+[normal]*3
    for i,v in enumerate(sequence):
        sampled=datetime.fromtimestamp((start+i*60000)/1000,timezone.utc).isoformat(timespec="milliseconds")
        reply=chief.call("/monitor/"+code+"/samples",dict(messageId=f"tick-{i}",sampledAt=sampled,metric=metric,unit=unit,value=v))
        require(reply["result"]=="已采纳","历史演示样本被意外拒绝")
    for reader in (chief,patrol):
        view=reader.call("/monitor")
        item=one(view["points"],code=code)
        alarm=one(view["alarms"],code=code)
        require(alarm["openedAt"]==start+3*60000 and alarm["restoredAt"]==start+7*60000 and
                alarm["peak"]==outside and alarm["revision"]==1,"越限与恢复时序不符")
        require(item["activeId"] is None and item["state"]=="断报" and item["sampledAt"]==start+7*60000,
                "历史回放误判为实时正常")
    out.append(dict(case=f"T19-0{idx}",point=code,device=device,metric=metric,unit=unit,series=sequence,
                    alarmId=alarm["id"],openedAt=alarm["openedAt"],restoredAt=alarm["restoredAt"],state=item["state"]))
print(json.dumps(dict(ok=True,roles=["chief","patrol"],startMs=start,results=out),ensure_ascii=False,indent=2))
