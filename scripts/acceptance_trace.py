"""RC4 additional checks on an isolated demo. Creates an order and toggles the test account chief2."""
import argparse
import json
import time
from datetime import datetime, timezone
from uuid import uuid4
from urllib.error import HTTPError
from urllib.request import Request, ProxyHandler, build_opener, HTTPCookieProcessor
from smoke import Client, one, require

parser = argparse.ArgumentParser()
parser.add_argument("--isolated", action="store_true", required=True)
parser.add_argument("--port", type=int, required=True)
port = parser.parse_args().port
require(1<=port<=65535 and port!=18080, "请指定隔离库")
root=f"http://127.0.0.1:{port}/api/v1"
patrol, chief, tech, admin, alternate = [Client(root,n) for n in ("patrol","chief","tech","admin","chief2")]
evidence={"at":datetime.now(timezone.utc).isoformat()}
label="密封复核-"+uuid4().hex[:8]
data=dict(category="其他",deviceCode="P-01",description=label,estimate=990)
key=str(uuid4())
for _ in range(2):
    patrol.call("/work-orders",data,key=key)
first=one(chief.rows("orders"),description=label)
oid=first["id"]
path=f"/work-orders/{oid}/actions"
msg=one(chief.rows("inbox"),orderId=oid,done=False)
for _ in range(2):
    chief.call(f'/inbox/{msg["id"]}/read',{})
one(chief.rows("inbox"),orderId=oid,seen=True,done=False)
one(chief.rows("orders"),id=oid,status="待审核")
secret="不应记入审计-"+uuid4().hex
request=Request(root+path,data=json.dumps(dict(action="审核通过",note=secret,version=1)).encode(),
    headers={"X-CSRF-TOKEN":alternate.csrf,"Idempotency-Key":str(uuid4()),"Content-Type":"application/json"})
require(one(admin.rows("users"),username="chief2")["enabled"],"账号不是测试基线")
admin.call("/users/chief2",dict(enabled=False))
try:
    evidence["disabledAt"]=datetime.now(timezone.utc).isoformat()
    try:
        build_opener(ProxyHandler({}),HTTPCookieProcessor(alternate.jar)).open(request,timeout=10)
        raise AssertionError("停用后原会话仍可提交")
    except HTTPError as error:
        require(error.code==401,"停用后应重登")
        rid=error.headers["X-Request-Id"]
        error.close()
    audit=one(admin.rows("audit"),requestId=rid,actor="chief2",status=401)
    require(secret not in str(audit) and audit["route"]=="/api/v1"+path,"日志异常")
    evidence["denied"]=audit
    one(chief.rows("orders"),id=oid,version=1,status="待审核")
finally:
    admin.call("/users/chief2",dict(enabled=True))

steps=[(chief,"退回补充","待补充","补充位置"),(patrol,"重新提交","待审核","轴封"),
       (chief,"审核通过","待派单","信息完整"),(chief,"派单","待接单","选择维修员"),
       (tech,"接单","已接单","确认接单"),(tech,"开始维修","维修中","到达现场")]
pending=[]
for version,(actor,action,status,note) in enumerate(steps,1):
    body=dict(action=action,note=note,version=version,assignee="tech")
    if action=="开始维修":
        time.sleep(1.1)
    actor.call(path,body)
    if action=="审核通过":
        actor.call(path,body,expect=(409,))
        one(chief.rows("inbox"),id=msg["id"],done=True)
    if action=="派单":
        pending.append(one(tech.rows("inbox"),orderId=oid,done=False)["id"])
    row=one(chief.rows("orders"),id=oid,no=first["no"],status=status,version=version+1)
    require(row["reviewRound"]==(1 if version==1 else 2),"轮次异常")
events=[e for e in chief.rows("events") if e["orderId"]==oid]
require([e["action"] for e in events]==["人工报修"]+[s[1] for s in steps],"事件错误")
for event,step in zip(events[1:],steps):
    require(step[3] in event["note"], "意见缺失")
require(events[-2]["createdAt"]<events[-1]["createdAt"],"接单时刻应早于开工")
evidence.update(order=first["no"],auditRound=row["reviewRound"],events=events,assignedInbox=pending)

def lookup(text):
    return chief.call("/assistant",dict(task="查手册",query=text))
answers=[lookup(q) for q in ("水泵流量不足","循环泵供水偏低","月球车故障")]
for reply in answers[:2]:
    ref=reply["sources"][0]
    require(ref["id"].startswith("OB-M01 §2") and ref["excerpt"] in reply["answer"],"章节不符")
require(not answers[-1]["sources"] and answers[-1]["answer"]=="授权范围内证据不足，请补充设备、故障现象或工单编号。","无依据答复异常")
evidence.update(answers=answers,ok=True)
print(json.dumps(evidence,ensure_ascii=False,indent=2))
