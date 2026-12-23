"""Write two pending orders in a disposable local demo. Verify old links after a site switch."""
import argparse
import json
from datetime import datetime, timezone
from uuid import uuid4
from smoke import Client, require, one

parser = argparse.ArgumentParser()
parser.add_argument("--port", type=int, required=True)
parser.add_argument("--isolated", action="store_true", required=True)
port = parser.parse_args().port
require(1 <= port <= 65535 and port != 18080, "只在专用测试实例运行")
root = f"http://127.0.0.1:{port}/api/v1"
chief, patrol = Client(root, "chief"), Client(root, "patrol")
links = []
for index in range(2):
    label = "跨园区复查-"+uuid4().hex[:12]
    patrol.call("/work-orders",dict(deviceCode="P-01",description=label,category="其他"))
    report = one(chief.rows("orders"),description=label,status="待审核")
    msg = one(chief.rows("inbox"),orderId=report["id"],done=False)
    links.append(dict(order=report["id"],message=msg["id"],version=report["version"]))

def url(item):
    return f'/inbox/{item["message"]}/read'

key = str(uuid4())
chief.call(url(links[0]),{},key=key)
chief.call(url(links[0]),{},key=key)
chief.call("/enterprise/switch",dict(site="EAST"))
invalid = chief.call("/inbox",expect=(401,))
east = Client(root,"chief")
try:
    hidden = east.call("/inbox")
    require(not any(m["id"]==r["message"] for m in hidden for r in links),"切换后旧通知仍可见")
    require(not any(m["id"]==r["order"] for m in east.rows("orders") for r in links),"切换后旧工单仍可见")
    replay = east.call(url(links[0]),{},key=key,expect=(403,))
    write = east.call(url(links[1]),{},expect=(403,))
    order = east.call(f'/work-orders/{links[1]["order"]}/actions',
                      dict(action="审核通过",version=links[1]["version"],note="应拒绝"),expect=(403,))
finally:
    east.call("/enterprise/switch",dict(site="MAIN"))
chief = Client(root,"chief")
for index,item in enumerate(links):
    row = one(chief.rows("inbox"),orderId=item["order"],done=False)
    require(row["seen"] == (index==0),"已读标志被错误修改")
    item["seen"] = row["seen"]
    one(chief.rows("orders"),id=item["order"],version=item["version"],status="待审核")
print(json.dumps(dict(at=datetime.now(timezone.utc).isoformat(),ok=True,records=links,
       priorSession=invalid,oldReceipt=replay,oldMessage=write,oldOrder=order,
       status="切回后原两张单均待审核，各有一条待办"),ensure_ascii=False,indent=2))
