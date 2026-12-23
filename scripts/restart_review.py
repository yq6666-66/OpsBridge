"""Run before/after an isolated demo restart. Store checkpoint outside the repository."""
from pathlib import Path
import json,argparse
from smoke import Client,one,require
from uuid import uuid4

p=argparse.ArgumentParser()
p.add_argument("--port",required=True,type=int)
p.add_argument("--isolated",required=True,action="store_true")
p.add_argument("stage",choices=["before","after"])
p.add_argument("checkpoint",type=Path)
args=p.parse_args()
api=f"http://127.0.0.1:{args.port}/api/v1"
admin,chief,store,patrol=[Client(api,x) for x in ("admin","chief","store","patrol")]
def mode(value):
    for target in ("WECOM","ERP"):
        admin.call("/enterprise/mode",dict(target=target,mode=value))
def snapshot():
    w=chief.call("/workspace")
    return {"tasks":w["tasks"],"orders":w["orders"],"events":w["events"],"stock":w["stock"],"ledger":store.rows("ledger")}
def events():
    return admin.call("/enterprise")["events"]
if args.stage=="before":
    require(not args.checkpoint.exists(),"使用新检查点")
    admin.call("/enterprise/run",{})
    mode("断连")
    original=snapshot()
    marker="重启检查-"+uuid4().hex[:8]
    data=dict(category="其他",description=marker,deviceCode="P-01")
    admin.call("/users/chief2",dict(enabled=False))
    try:
        chief.call("/work-orders",data,expect=(409,))
        require(snapshot()==original,"失败的自报工单留下部分数据")
    finally:
        admin.call("/users/chief2",dict(enabled=True))
    last=max(e["id"] for e in events())
    no=patrol.call("/work-orders",data)["result"]
    receipt=store.call("/receipts",dict(partCode="SP-001",bin="A01",qty=2,price=10))["result"]
    pending=[e for e in events() if e["id"]>last and e["state"]=="待发送"]
    require({e["target"] for e in pending}=={"ERP","WECOM"},"两端事件缺失")
    args.checkpoint.write_text(json.dumps(dict(work=snapshot(),pending=pending,no=no,receipt=receipt,marker=marker)),encoding="utf8")
    print("checkpoint ready")
else:
    first=json.loads(args.checkpoint.read_text(encoding="utf8"))
    now=snapshot()
    require(now==first["work"],"重启前后数据不一致")
    require(one(now["orders"],description=first["marker"])["no"]==first["no"],"回滚单残留")
    mode("正常")
    for item in first["pending"]:
        if one(events(),id=item["id"])["state"]=="待人工补发":
            admin.call("/enterprise/retry",dict(id=item["id"]))
    def check():
        admin.call("/enterprise/run",{})
        rows=events()
        ack={}
        for item in first["pending"]:
            delivered=one(rows,id=item["id"],event_key=item["event_key"])
            require(delivered["state"]=="已确认" and delivered["receipt"],"发送结果不符")
            ack[item["event_key"]]=delivered["receipt"]
        return ack
    receipts=check()
    require(receipts==check() and snapshot()==now,"重试发生重复变更")
    print(json.dumps(dict(ok=True,counts={k:len(v) for k,v in now.items()},rollback=True,
        order=first["no"],voucher=first["receipt"],receipts=receipts),indent=2,ensure_ascii=False))
