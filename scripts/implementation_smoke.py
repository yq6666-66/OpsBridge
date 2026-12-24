"""在全新或独立演示库核对实施中心权限、批次复用与问题闭环。"""
import argparse
from datetime import datetime, timezone
import json
from uuid import uuid4
from smoke import Client, one, require, simultaneous


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--isolated", action="store_true", required=True)
    parser.add_argument("--port", type=int, required=True)
    args = parser.parse_args()
    require(1 <= args.port <= 65535 and args.port != 18080, "请使用独立演示端口")
    origin = f"http://127.0.0.1:{args.port}/api/v1"
    admin, tech = Client(origin, "admin"), Client(origin, "tech")
    root = "/implementation"
    issues, mapping = root + "/issues", root + "/mapping"
    tech.call(root, expect=(403,))
    tech.call(mapping, expect=(403,))
    tech.call(issues, {}, expect=(403,))
    initial = admin.call(root)
    require(initial["demo"] and initial["checks"] and initial["owners"], "缺少管理员上线检查")
    headers = admin.call(mapping)["PART"]
    require(headers[0] == "备件编码", "目标字段与模板不一致")
    code = "RC8-" + uuid4().hex[:10].upper()
    row = [code, "实施核对件", "耗材", "XM-90", "件"]
    payload = {"type": "PART", "sourceHeaders": ["物料号", "名称", "类别", "型号", "单位"], "rows": [row]}
    admin.call(mapping, {**payload, "sourceHeaders": ["同名"] * 5}, expect=(400,))
    invalid = admin.call(mapping, {**payload, "rows": [row, row]})
    require(invalid["status"] == "INVALID" and invalid["errorCount"] > 0, "重复编码预检未拦截")
    valid = admin.call(mapping, payload)
    require(valid["status"] == "READY", "修正数据未通过预检")
    commit = "/imports/" + valid["batchId"] + "/commit"
    first = admin.call(commit, {"version": valid["version"]})
    replay = admin.call(commit, {"version": valid["version"]})
    require(first["voucherNos"] and first["voucherNos"] == replay["voucherNos"], "确认批次重试结果不一致")
    batch = one(admin.call(root)["batches"], batchId=valid["batchId"])
    require(batch["status"] == "COMMITTED" and batch["voucher"] == first["voucherNos"][0], "实施中心与导入凭证不符")
    problem = {"owner": "admin", "state": "待处理", "note": "演练 " + code}
    key = str(uuid4())
    replies = simultaneous([lambda: Client(origin, "admin").call(issues, problem, key=key) for _ in range(2)])
    issue_id = replies[0]["id"]
    require(replies[1]["id"] == issue_id, "弱网重试生成了重复问题")
    admin.call(issues, {**problem, "note": "变更申请"}, key=key, expect=(409,))
    update = {"id": issue_id, "version": 1, "state": "待复测", "note": "修复版本 " + code}
    admin.call(issues, {**update, "state": "已关闭"}, expect=(409,))
    admin.call(issues, update)
    admin.call(issues, update, expect=(409,))
    admin.call(issues, {**update, "version": 2, "state": "待处理", "note": "复测失败演练"})
    admin.call(issues, {**update, "version": 3})
    admin.call(issues, {**update, "version": 4, "state": "已关闭", "note": "自动化复核 " + code})
    final = admin.call(root)
    issue = one(final["issues"], id=issue_id)
    history = [e["state"] for e in final["events"] if e["issueId"] == issue_id]
    require(issue["state"] == "已关闭" and history == ["待处理", "待复测", "待处理", "待复测", "已关闭"], "问题历史不完整")
    print(json.dumps({"at": datetime.now(timezone.utc).isoformat(), "ok": True, "schema": final["schema"],
                      "batch": batch, "issue": issue_id, "history": history, "scope": "隔离库 HTTP 技术验证，未代替验收",
                      "checks": final["checks"]}, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
