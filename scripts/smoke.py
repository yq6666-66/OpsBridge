"""V1.0 HTTP 演练。仅对全新隔离演示库执行，会写入模拟单据和库存流水。

python -X utf8 scripts/smoke.py --port 18081 --isolated
标准输出为一份 JSON。分支号只标识相关场景，不能替代界面和人工验收。
"""
import argparse
import copy
import json
import sys
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from http.cookiejar import CookieJar
from urllib.error import HTTPError
from urllib.parse import urlencode
from urllib.request import (HTTPCookieProcessor, HTTPRedirectHandler,
                            ProxyHandler, Request, build_opener)
from uuid import uuid4


class Failure(Exception):
    """仅透出固定文案、业务码和状态码，避免原始响应泄露。"""


def require(ok, message):
    if not ok:
        raise Failure(message)


def one(rows, **where):
    matches = [r for r in rows if all(r.get(k) == v for k, v in where.items())]
    require(len(matches) == 1, f"按 {','.join(where)} 查询应有唯一记录，实际 {len(matches)} 条")
    return matches[0]


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


class Client:
    def __init__(self, origin, user):
        self.origin, self.jar, self.csrf = origin, CookieJar(), None
        session = self.call("/session")
        require(session.get("demo") is True, "拒绝写入非演示环境")
        self.csrf = session["csrf"]
        self.call("/login", {"username": user, "password": "local-demo"})
        session = self.call("/session")
        require(session["user"]["username"] == user, "登录后账号不一致")
        self.csrf = session["csrf"]

    def call(self, path, data=None, *, key=None, expect=(200, 201, 204),
             discard=False, csrf=True):
        body, headers = None, {"Accept": "application/json"}
        if key:
            headers["Idempotency-Key"] = key
        if data is not None:
            if csrf:
                headers["X-CSRF-TOKEN"] = self.csrf
            if path == "/login":
                body = urlencode(data).encode()
                headers["Content-Type"] = "application/x-www-form-urlencoded"
            else:
                headers.setdefault("Idempotency-Key", str(uuid4()))
                headers["Content-Type"] = "application/json"
                body = json.dumps(data, ensure_ascii=False).encode()
        opener = build_opener(ProxyHandler({}), NoRedirect(), HTTPCookieProcessor(self.jar))
        req = Request(self.origin + path, data=body, headers=headers)
        try:
            response = opener.open(req, timeout=20)
        except HTTPError as err:
            response = err
        with response:
            status = response.code
            raw = b"" if discard else response.read()
        if status not in expect:
            raise Failure(f"{req.get_method()} {path.split('?')[0]} 预期 {expect}，收到 HTTP {status}")
        if status >= 400:
            return status
        return json.loads(raw) if raw else {}

    def rows(self, name):
        return self.call("/workspace")[name]


def simultaneous(actions):
    gate = threading.Barrier(len(actions), timeout=10)

    def run(action):
        gate.wait()
        return action()

    with ThreadPoolExecutor(max_workers=len(actions)) as pool:
        return list(pool.map(run, actions))


def exercise(origin, result, workers):
    stage_start = time.monotonic()

    def stage(name):
        nonlocal stage_start
        stage_start = time.monotonic()
        result["running"] = name

    def passed(**facts):
        result["checks"].append({"scenario": result.pop("running"),
                                 "elapsedMs": round(1000 * (time.monotonic() - stage_start)),
                                 **facts})

    stage("登录、演练数据和跨站请求保护")
    chief, patrol, tech, store, qa = [
        Client(origin, u) for u in ("chief", "patrol", "tech", "store", "qa")
    ]
    seal, spare = "SP-001", "SP-002"

    def stock(part):
        return one(store.rows("stock"), partCode=part, bin="A01")["qty"]

    def issues(part):
        return [e for e in store.rows("ledger")
                if e["partCode"] == part and e["bin"] == "A01" and e["delta"] < 0]

    def warnings():
        return sum("库存预警" in m["title"] for m in store.rows("inbox"))

    require((stock(seal), stock(spare)) == (3, 1), "请使用全新测试库，期初应为 3、1")
    before, alerts = {p: len(issues(p)) for p in (seal, spare)}, warnings()
    marker = "演练-" + uuid4().hex[:8]
    task = dict(deviceCode="P-01", period="2031-06-18", assignee="patrol")
    chief.call("/inspection-tasks", task, csrf=False, expect=(403,))
    passed(roles=5, csrfRejected=True)

    stage("T04-01 重复调度与巡检报修")
    chief.call("/inspection-tasks", task)
    chief.call("/inspection-tasks", task, expect=(200, 201, 204, 409))
    item = one(patrol.rows("tasks"), **task)
    require(item["status"] == "待巡检", "巡检任务已处理，请换全新演练库")
    route = f"/inspection-tasks/{item['id']}/results"
    record = dict(deviceCode="P-01", remark=marker, abnormal=True, category="机械故障")
    patrol.call(route, dict(record, deviceCode="P-02"), expect=(400, 403, 409))
    require(one(patrol.rows("tasks"), **task)["status"] == "待巡检", "错设备推进任务")
    patrol.call(route, record)
    require(one(patrol.rows("tasks"), **task)["status"] == "已报修", "未回写任务状态")
    order = one([r for r in chief.rows("orders") if marker in r["description"]])
    oid = order["id"]
    passed(taskId=item["id"], orderId=oid, mismatchRejected=True)

    def check_order(status):
        current = one(chief.rows("orders"), id=oid)
        require(current["status"] == status, f"工单未进入{status}")
        require(current["no"] == order["no"], "工单号改变")
        return current

    def act(who, action, target, *, assignee=None, denied=False):
        data = dict(action=action, note=f"{action}，模拟现场复核", version=one(
            chief.rows("orders"), id=oid)["version"])
        if assignee:
            data["assignee"] = assignee
        who.call(f"/work-orders/{oid}/actions", data,
                 expect=(400, 403, 409) if denied else (200, 201, 204))
        check_order(target)

    stage("T05-01、T05-02、T05-05 退回补充、越权审批、改派与开工顺序")
    check_order("待审核")
    act(patrol, "审核通过", "待审核", denied=True)
    act(chief, "退回补充", "待补充")
    act(patrol, "重新提交", "待审核")
    act(chief, "审核通过", "待派单")
    act(chief, "派单", "待接单", assignee="tech2")
    former = Client(origin, "tech2")
    act(chief, "改派", "待接单", assignee="tech")
    act(former, "接单", "待接单", denied=True)
    act(tech, "开始维修", "待接单", denied=True)
    act(tech, "接单", "已接单")
    act(tech, "开始维修", "维修中")
    passed(unauthorizedApprovalRejected=True, formerAssigneeRejected=True, earlyStartRejected=True)

    def apply_pick(**fields):
        previous = {r["id"] for r in tech.rows("pickings")}
        tech.call("/pickings", dict(orderId=oid, **fields))
        pick = one([p for p in tech.rows("pickings") if p["id"] not in previous],
                   orderId=oid)
        ref = pick["id"]
        chief.call(f"/pickings/{ref}/actions", {"action": "批准"})
        return ref

    def issue(ref, **opts):
        return store.call(f"/pickings/{ref}/actions", {"action": "出库"}, **opts)

    def line(part, qty):
        return dict(partCode=part, bin="A01", qty=qty)

    stage("T06-03 多行缺料整单回滚")
    short = apply_pick(items=[line(seal, 2), line(spare, 2)])
    failed_key = str(uuid4())
    issue(short, key=failed_key, expect=(400, 409))
    path = f"/pickings/{short}/issue-result"
    require(store.call(path, key=failed_key)["resultState"] == "NOT_ISSUED", "回滚凭据不符")
    require(store.call(path, key=str(uuid4()))["resultState"] == "UNRESOLVED", "未知请求误判")
    tech.call(path, key=failed_key, expect=(403,))
    require(one(store.rows("pickings"), id=short)["status"] == "待出库", "缺料后状态错误")
    require((stock(seal), stock(spare)) == (3, 1), "缺料导致部分入账")
    require(all(len(issues(p)) == before[p] for p in before), "缺料产生扣减流水")
    tech.call(f"/pickings/{short}/actions", {"action": "撤回"})
    passed(balances=[3, 1], newDeductions=0, rollbackProof=True, unrelatedKey="UNRESOLVED")

    stage("T06-01 至 T06-02 同单并发、丢弃响应体后查回原凭证")
    ref = apply_pick(**line(seal, 1))
    require(stock(seal) == 3, "审批扣减库存")
    act(tech, "提交完工", "维修中", denied=True)
    first = str(uuid4())
    keys = [first] * (workers // 2) + [str(uuid4()) for _ in range(workers - workers // 2)]
    simultaneous([lambda k=k: issue(ref, key=k, discard=True) for k in keys])
    result_path = f"/pickings/{ref}/issue-result"
    found = store.call(result_path, key=first)
    require(found["resultState"] == "ISSUED" and found.get("issueNo"), "未查到原凭证")
    voucher = found["issueNo"]
    issue(ref, key=first)
    ledger = issues(seal)
    require(len(ledger) == before[seal] + 1, "重复扣减流水")
    require(one(ledger, voucher=voucher)["delta"] == -1, "原凭证与扣减流水不符")
    require(stock(seal) == 2 and warnings() == alerts + 1, "结余或预警次数错误")
    passed(pickingId=ref, workers=workers, uniqueKeys=len(set(keys)), issueNo=voucher,
           newDeductions=1, balance=2, warningsAdded=1)

    stage("T06-04 两张领料单争用最后一件")
    refs = [apply_pick(**line(spare, 1)) for _ in range(2)]
    replies = simultaneous([lambda i=i: issue(i, expect=(200, 201, 204, 400, 409))
                            for i in refs])
    require(sum(isinstance(r, int) for r in replies) == 1, "争用应恰好拒绝一次")
    picks = [r for r in store.rows("pickings") if r["id"] in refs]
    one(picks, status="已出库")
    pending = one(picks, status="待出库")
    require(stock(spare) == 0 and len(issues(spare)) == before[spare] + 1, "争用记账错误")
    tech.call(f"/pickings/{pending['id']}/actions", {"action": "撤回"})
    passed(pickingIds=refs, newDeductions=1, balance=0)

    stage("T05-03 至 T05-04 返修、独立验收和旧出库重放")
    act(tech, "提交完工", "待验收")
    act(tech, "验收通过", "待验收", denied=True)
    act(qa, "退回返修", "维修中")
    act(tech, "提交完工", "待验收")
    act(qa, "验收通过", "已验收")
    actions = [e["action"] for e in chief.rows("events") if e["orderId"] == oid]
    require(actions.count("提交完工") == 2 and actions.count("退回返修") == 1
            and actions.count("验收通过") == 1, "返修历史不完整")
    issue(ref, expect=(200, 201, 204, 400, 409))
    require(store.call(result_path, key=first)["issueNo"] == voucher, "原凭证变化")
    require(stock(seal) == 2 and len(issues(seal)) == len(ledger), "验收后重复扣减")
    passed(submissions=2, inspections=2, status="已验收")

    stage("T16-01 至 T16-03 分类停用、同键报修重试、已读与办结")
    admin = Client(origin, "admin")
    admin.call("/categories", dict(name=marker, enabled=True))
    manual = dict(deviceCode="P-01", category=marker, description="独立报修-" + marker)
    request_key = str(uuid4())
    patrol.call("/work-orders", manual, key=request_key)
    patrol.call("/work-orders", manual, key=request_key)
    manual_order = one(chief.rows("orders"), category=marker)
    mid = manual_order["id"]
    pending = one(chief.rows("inbox"), orderId=mid, done=False)
    chief.call(f"/inbox/{pending['id']}/read", {})
    require(one(chief.rows("inbox"), id=pending["id"], done=False)["seen"],
            "标记已读错误办结通知")
    current = one(chief.rows("orders"), id=mid, status="待审核")
    chief.call(f"/work-orders/{mid}/actions", dict(action="审核通过", note="现场核查完成",
                                                version=current["version"]))
    require(one(chief.rows("inbox"), id=pending["id"])["done"], "审批未办结旧待办")
    admin.call("/categories", dict(name=marker, enabled=False))
    patrol.call("/work-orders", manual, expect=(400, 409))
    one(chief.rows("orders"), id=mid, category=marker, status="待派单")
    passed(orderId=mid, initialNotifications=1, inactiveCategoryRejected=True)

    stage("T01-03 注销后重用旧会话")
    stale = copy.copy(chief)
    stale.jar = CookieJar()
    for cookie in chief.jar:
        stale.jar.set_cookie(copy.copy(cookie))
    chief.call("/logout", {})
    stale.call("/workspace", expect=(401, 403))
    passed(oldSessionRejected=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--isolated", action="store_true", required=True,
                        help="确认目标已连接全新、可写、独立测试库")
    parser.add_argument("--port", type=int, default=18081)
    parser.add_argument("--workers", type=int, choices=range(2, 33), default=8)
    args = parser.parse_args()
    result = {"startedAt": datetime.now(timezone.utc).isoformat(), "ok": False,
              "scope": "HTTP 模拟分岗，未验证真实界面或实际网络超时", "checks": []}
    start = time.monotonic()
    try:
        exercise(f"http://127.0.0.1:{args.port}/api/v1", result, args.workers)
        result["ok"] = True
    except Failure as err:
        result["error"] = str(err)
    except Exception as err:
        result["error"] = type(err).__name__
    result["elapsedMs"] = round(1000 * (time.monotonic() - start))
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0 if result["ok"] else 1


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8")
    sys.exit(main())
