"""Exercise RC5 IAM on a disposable, seeded demo. Writes two post templates and audit rows."""
import argparse
import json
from datetime import datetime, timezone
from uuid import uuid4
from smoke import Client, require, one


def run(port):
    require(1 <= port <= 65535 and port != 18080, "仅允许专用隔离实例")
    url = f"http://127.0.0.1:{port}/api/v1"
    route = "/enterprise/organization"
    admin, summary, tech = (Client(url, u) for u in ("admin", "summary", "tech"))
    suffix = uuid4().hex[:8]
    department = "东园交接演练" + suffix

    def staff():
        return one(admin.call(route)["staff"], username="summary")

    old = staff()
    require(old["role_code"] == "SUMMARY" and not old["post_id"], "需要尚未调整过汇总岗位的隔离演示库")
    require(not admin.call(route+"/pending?username=summary"), "汇总岗位仍有待处理单据")
    tech.call(route, expect=(403,))
    tech.call(route + "/departments", dict(department=department), expect=(403,))
    admin.call(route + "/departments", dict(department=department))
    post = dict(department=department, name="东园收货员", role="STORE",
                site="EAST", area="*", warehouse="WH03", price=False, multi=False)
    admin.call(route+"/posts", dict(post, role="ADMIN"), expect=(403,))
    admin.call(route+"/posts", dict(post, warehouse="WH01"), expect=(409,))
    admin.call(route+"/posts", post)
    original = dict(department=old["department"], name="汇总复原"+suffix,
                    role=old["role_code"], site=old["site_code"], area=old["area_scope"],
                    warehouse=old["warehouse_scope"], price=old["price_access"], multi=bool(old["extra_site"]))
    admin.call(route+"/posts", original)
    posts = admin.call(route)["posts"]
    change = dict(username="summary", version=old["auth_version"],
                  postId=one(posts, name=post["name"], department=department)["id"])
    restore = one(posts, name=original["name"])["id"]
    admin.call(route+"/assign", change)
    try:
        summary.call("/workspace", expect=(401,))
        admin.call(route+"/assign", change, expect=(409,))
        receiver = Client(url, "summary")
        require(receiver.call("/session")["user"]["role"] == "STORE", "新角色未生效")
        workspace = receiver.call("/workspace")
        require(workspace["scope"]["site"] == "EAST" and not workspace["priceAccess"], "园区或价格范围不符")
        require(not any(d["code"] == "P-01" for d in workspace["devices"]), "默认园区明细泄露")
        require(staff()["warehouse_scope"] == "WH03", "未限制到目的仓")
        require(not receiver.call("/enterprise").get("changes"), "读取了后台变更记录")
    finally:
        current = staff()
        require(current["post_id"] == change["postId"], "测试账号被其他操作改变，停止以免覆盖")
        admin.call(route+"/assign", dict(username="summary", postId=restore, version=current["auth_version"]))
    receiver.call("/workspace", expect=(401,))
    require(not Client(url,"summary").rows("devices"), "汇总账号复原失败")
    changes = [r for r in admin.call("/enterprise")["changes"]
               if r["kind"]=="岗位调整" and r["subject"]=="summary"]
    require(len(changes) >= 2 and all(r["request_id"] and r["actor"]=="admin" for r in changes[:2]),
            "审计缺少操作者或请求编号")
    return dict(at=datetime.now(timezone.utc).isoformat(), ok=True,
                checks=["普通员工不可读写组织配置", "禁止管理员岗位模板和跨园区错配", "变更与复原均使旧会话失效",
                        "过时授权版本被拒绝", "东园仓管范围隔离", "复原汇总角色并核对两笔审计"],
                audit=[r["request_id"] for r in changes[:2]])


if __name__ == "__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("--port",type=int,required=True)
    parser.add_argument("--isolated",action="store_true",required=True)
    print(json.dumps(run(parser.parse_args().port), ensure_ascii=False, indent=2))
