"""Run after smoke.py on a dedicated new demo DB. Never use a customer database."""
from datetime import datetime, timezone, timedelta
from uuid import uuid4
import argparse
import json
import sys
from smoke import Client, require, one


def run(port):
    origin = f"http://127.0.0.1:{port}/api/v1"
    def login(name):
        return Client(origin, name)
    chief, patrol, admin, lead, east, second, store, summary = map(login,
        ("chief", "patrol", "admin", "lead", "east", "chief2", "store", "summary"))
    checks = []
    def passed(name):
        checks.append(name)
        print(name, file=sys.stderr)
    require(all(x["area"]=="A区" for x in second.rows("devices")), "区域泄漏")
    require(not second.rows("ledger") and not second.call("/materials")["price"], "价格越权")
    require(not east.rows("orders") and all(r["warehouse"]=="WH03" for r in east.rows("stock")), "园区泄漏")
    s = summary.call("/workspace")
    require(not any(s[k] for k in ("devices","users","orders","stock","events")), "汇总用户可读明细")
    require("details" not in summary.call("/reports/operations"), "明细越权")
    second.call("/work-orders", dict(deviceCode="L-05",description="越区",category="其他"),expect=(403,))
    passed("区域、园区、价格和只读汇总隔离")
    def report(by,price,urgency="普通"):
        res=by.call("/work-orders",dict(deviceCode="P-01",description="循环泵异常 "+uuid4().hex[:6],
                   priority=urgency,estimate=price,category="其他"))
        return one(chief.rows("orders"),no=res["result"])
    def act(by,order,action,*expected):
        data=dict(action=action,note=action,version=order["version"],round=order["reviewRound"],assignee="tech")
        path=f"/work-orders/{order['id']}/actions"
        by.call(path,data,expect=expected or (200,))
        return one(chief.rows("orders"),id=order["id"])
    mine=report(chief,500)
    require(act(chief,mine,"审核通过",403)["status"]=="待审核","自批")
    for amount,urgency in ((999,"普通"),(1000,"普通"),(0,"紧急"),(1000,"紧急")):
        o=act(chief,report(patrol,amount,urgency),"审核通过")
        if amount==999:
            require(o["status"]=="待派单","普通单误复审")
            continue
        require(o["status"]=="待复审","漏复审")
        act(chief,o,"派单",409)
        act(chief,o,"复审通过",403)
        if amount==0:
            returned=act(lead,o,"复审退回")
            newer=act(patrol,returned,"重新提交")
            stale=act(lead,o,"复审通过",409)
            require(newer==stale and newer["reviewRound"]==2 and newer["status"]=="待审核","旧审批生效")
            o=act(chief,newer,"审核通过")
        require(act(lead,o,"复审通过")["status"]=="待派单","复审失败")
    passed("T18 四种条件、自批与旧审批轮次")
    code="TEST-"+uuid4().hex[:8]
    date=datetime.now(timezone(timedelta(hours=8))).date().isoformat()
    def asset(action,**kw):
        chief.call("/enterprise/assets",dict(action=action,code=code,**kw))
    asset("采购登记",name="保养样本",model="T",area="A区")
    asset("启用")
    asset("保养计划",days=30,date=date)
    asset("停用")
    chief.call("/enterprise/run",{})
    def pm():
        return [w for w in chief.rows("orders") if w["deviceCode"]==code and w["orderType"]=="MAINT"]
    require(not pm(),"停用仍调度")
    asset("启用")
    for _ in range(2):
        chief.call("/enterprise/run",{})
    require(len(pm())==1,"重复或遗漏保养单")
    chief.call("/enterprise/assets",dict(code=code,action="报废"),expect=(409,))
    passed("保养停启、幂等调度及未结工单拦截报废")
    def ask(task,q,who=chief):
        return who.call("/assistant",dict(task=task,query=q))
    case=one([o for o in chief.rows("orders") if o["deviceCode"]=="P-01" and o["status"]=="已验收"][:1])["no"]
    for task,q in (("查手册","水温"),("相似案例","P-01"),("排查建议","风机振动"),("报修草稿","水泵漏水"),
                   ("维修总结",case),("指标查询","本月故障率"),("月报草稿","上月月报")):
        res=ask(task,q)
        require(res["sources"],task)
        if task in {"报修草稿","月报草稿","维修总结"} and "降级" in res["engine"]:
            require("草稿功能已关闭" in res["answer"],"模型离线时生成草稿")
    require(not ask("查手册","月球车故障")["sources"] and not ask("维修总结",case,east)["sources"],"虚构引用或越区")
    store.call("/assistant",dict(task="查手册",query="泵"),expect=(403,))
    passed("七类助手任务、无依据、越区案例与岗位拒绝")
    def mode(value):
        admin.call("/enterprise/mode",dict(target="ERP",mode=value))
    def send():
        admin.call("/enterprise/run",{})
        return [r for r in admin.call("/enterprise")["events"] if r["target"]=="ERP"]
    send()
    mode("断连")
    store.call("/receipts",dict(partCode="SP-001",bin="A01",qty=1,price=10))
    event=send()[0]
    require(event["state"]=="待发送","断连误确认")
    mode("回执丢失")
    require(send()[0]["state"]=="待发送","首次丢失误确认")
    mode("正常")
    ack=send()[0]
    require(ack["state"]=="已确认" and ack["id"]==event["id"] and ack["receipt"]==send()[0]["receipt"],"凭证变更")
    passed("ERP 断连、回执丢失与原事件恢复")
    def wecom(value):
        admin.call("/enterprise/mode",dict(target="WECOM",mode=value))
    wecom("断连")
    trace=admin.call("/enterprise")["changes"][0]["request_id"]
    require(admin.call("/enterprise/diagnostics/"+trace)["changes"][0]["kind"]=="模拟接口","请求关联失效")
    patrol.call("/enterprise/diagnostics/"+trace,expect=(403,))
    report(patrol,10)
    for _ in range(3):
        send()
    failed=next(e for e in admin.call("/enterprise")["events"] if e["target"]=="WECOM" and e["state"]=="待人工补发")
    wecom("正常")
    admin.call("/enterprise/retry",dict(id=failed["id"]))
    admin.call("/enterprise/retry",dict(id=failed["id"]),expect=(409,))
    send()
    require(one(admin.call("/enterprise")["events"],id=failed["id"])["state"]=="已确认","人工补发失败")
    passed("T10 请求诊断权限及 T21 断连耗尽后原事件人工补发")
    user=dict(username="setup",site="MAIN",warehouse="WH01",area="*",minutes=30)
    setup=login("setup")
    setup.call("/imports",expect=(403,))
    admin.call("/enterprise/scope",user)
    setup.call("/imports",expect=(401,))
    setup=login("setup")
    setup.call("/imports")
    admin.call("/enterprise/scope",dict(user,minutes=0))
    setup.call("/imports",expect=(401,))
    login("setup").call("/imports",expect=(403,))
    passed("实施专员临时授权、撤权与旧会话失效")
    admin.call("/users/chief2",dict(enabled=False))
    second.call("/workspace",expect=(401,))
    second.call("/enterprise/run",{},expect=(401,403))
    admin.call("/users/chief2",dict(enabled=True))
    require(any(r["status"]==401 for r in admin.rows("audit")), "未记录拒绝")
    chief.call("/enterprise/switch",dict(site="EAST"))
    chief.call("/workspace",expect=(401,))
    switched=login("chief")
    require(not switched.rows("orders") and all(r["warehouse"]=="WH03" for r in switched.rows("ledger")), "切换后泄露")
    switched.call("/enterprise/switch",dict(site="MAIN"))
    passed("停用后查写拒绝、审计与切换园区")
    return dict(ok=True,checks=checks,recorded=datetime.now(timezone.utc).isoformat())


if __name__=="__main__":
    p=argparse.ArgumentParser()
    p.add_argument("--port",type=int,required=True)
    p.add_argument("--isolated",action="store_true",required=True)
    print(json.dumps(run(p.parse_args().port),ensure_ascii=False,indent=2))
