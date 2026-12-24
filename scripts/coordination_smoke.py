"""Exercise one newly reported work order in an isolated seeded OpsBridge demo."""
import argparse
import json
from datetime import datetime, timezone
from uuid import uuid4
from smoke import Client, require, one


def run(port):
    require(1 <= port <= 65535 and port != 18080, "仅允许专用隔离实例")
    url = f"http://127.0.0.1:{port}/api/v1"
    admin, chief, patrol, tech, peer, qa = [Client(url,u) for u in ("admin","chief","patrol","tech","tech2","qa")]
    policies = "/enterprise/review-policies"
    policy = admin.call(policies)[0]
    chief.call(policies,expect=(403,))
    admin.call(policies, dict(version=policy["revision"],amount=0,note="非法阈值"),expect=(409,))
    new = patrol.call("/work-orders",dict(deviceCode="P-01",category="其他",estimate=0,description="协作演练 "+uuid4().hex[:6]))
    no = new["result"]

    def order():
        return one(chief.rows("orders"),no=no)

    oid = order()["id"]
    path = f"/work-orders/{oid}/actions"
    detail = f"/work-orders/{oid}/coordination"
    require(chief.call(detail)["revision"] == policy["revision"],"未捕获初始复审版本")
    peer.call(detail,expect=(403,))

    def act(who,action,expect=(200,),**payload):
        return who.call(path,dict(action=action,note=action,version=order()["version"],**payload),expect=expect)

    act(chief,"审核通过")
    act(chief,"派单",assignee="tech")
    act(chief,"催办")
    act(chief,"催办",expect=(409,))
    act(tech,"接单")
    act(tech,"开始维修")
    command = dict(action="发起协作",note="复核读数",helper="tech2",version=order()["version"])
    key = str(uuid4())
    tech.call(path,command,key=key)
    tech.call(path,command,key=key)
    require(order()["version"]==command["version"]+1,"重试造成工单版本重复递增")
    act(tech,"发起协作",helper="tech2",expect=(409,))
    act(tech,"提交完工",expect=(409,))
    one(peer.rows("orders"),no=no)
    data = peer.call(detail)
    require("amount" not in data,"协作响应泄漏金额")
    task = one(data["helpers"],helper="tech2",state="待协作")
    act(tech,"提交协作",taskId=task["id"],expect=(403,))
    act(peer,"提交协作",taskId=task["id"])
    peer.call(detail,expect=(403,))
    require(not any(o["no"]==no for o in peer.rows("orders")),"协作结束后仍有工单可见性")
    act(tech,"提交完工")
    act(qa,"验收通过")
    require(order()["status"]=="已验收","协作单未验收")
    return dict(at=datetime.now(timezone.utc).isoformat(),ok=True,no=no,revision=policy["revision"],
                checks=["规则管理权限和金额校验","报修规则版本","催办频率控制","弱网重试只发起一次",
                        "协作未结阻断完工","非本人提交拦截","协作可见性回收","独立验收"])


if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("--port",type=int,required=True)
    parser.add_argument("--isolated",action="store_true",required=True)
    print(json.dumps(run(parser.parse_args().port),ensure_ascii=False,indent=2))
