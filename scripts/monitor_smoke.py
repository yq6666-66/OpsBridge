"""仅用于隔离演示库。写入 T-01 模拟读数、核查结论和一张待派单的故障工单。

python -B -X utf8 scripts/monitor_smoke.py --port 18102 --isolated
要求演示数据已初始化、T-01 为空且没有其他采集程序。标准输出是 JSON。
"""
import argparse
from datetime import datetime, timezone
from decimal import Decimal, ROUND_HALF_UP
import json
from urllib.parse import urlencode
from uuid import uuid4

from smoke import Client, one, require


def run(port):
    require(1 <= port <= 65535, "端口无效")
    url = f"http://127.0.0.1:{port}/api/v1"
    chief, patrol, qa, east, tech, summary = (
        Client(url, account) for account in ("chief", "patrol", "qa", "east", "tech", "summary")
    )
    measurements = "/monitor/T-01/samples"
    history = "/monitor/T-01/history"
    stats = "/monitor/metrics?" + urlencode({"area": "A区"})
    snapshot = chief.call("/monitor")
    source = one(snapshot["points"], code="T-01")
    require(snapshot["mqtt"] == "未启用", "请先在隔离实例停用 MQTT 采集")
    require(source["sampledAt"] is None and not chief.call(history)["samples"], "T-01 已有历史，请使用空白演示库")
    require((source["site"], source["area"], source["metric"], source["unit"],
             source["high"], source["cycles"], source["revision"]) == ("MAIN", "A区", "水温", "℃", 26, 3, 1),
            "测点或规则与演示基线不同")
    require(source["low"] <= 25.8, "恢复下限与基线不同")
    require(one(patrol.rows("devices"), code="P-01")["area"] == "A区", "循环泵区域异常")
    initial = chief.call(stats)
    require(initial["devices"] > 0 and len(initial["details"]) < 199, "仅适用小型隔离演示库")
    approved = {w["deviceCode"] for w in initial["details"]
                if w["status"] not in {"待审核", "待补充", "待复审"}}
    require(len(approved) == initial["failed"], "基线存在跨期工单，请换用空白演示库")
    summary.call("/monitor", expect=(403,))
    summary.call(history, expect=(403,))
    east.call(history, expect=(403,))
    require(not any(p["code"] == "T-01" for p in east.call("/monitor")["points"]), "跨园区展示测点")
    tech.call(stats, expect=(403,))
    before = summary.call(stats)
    require("details" not in before and "cost" not in before, "汇总角色可见明细或金额")
    require(before["created"] == initial["created"], "汇总与主管口径不同")

    batch = uuid4().hex[:10]
    anchor = chief.call("/monitor")["now"] - 1000

    def reading(n, value, suffix=""):
        instant = datetime.fromtimestamp((anchor + n * 60000) / 1000, timezone.utc)
        return dict(messageId=f"test-{batch}-{n}{suffix}", sampledAt=instant.isoformat(timespec="milliseconds"),
                    metric="水温", unit="℃", value=value)

    def send(n, value, expected="已采纳", suffix=""):
        result = chief.call(measurements, reading(n, value, suffix))
        require(result["result"] == expected, f"第 {n} 个周期判定不符")

    def point():
        return one(chief.call("/monitor")["points"], code="T-01")

    patrol.call(measurements, reading(-6, 26), expect=(403,))
    send(-6, 26)
    require(point()["consecutive"] == 0, "等于上限误计越限")
    send(-5, 26.2)
    send(-4, 26.4)
    send(-4, 26.4, "重复")
    require(point()["activeId"] is None, "重发提前触发告警")
    send(-3, 26.5)
    active = point()
    alarm_id = active["activeId"]
    require(alarm_id and active["state"] == "断报", "缺失活动告警或断报标记")
    send(-5, 25, "仅历史", "-late")
    require(point()["activeId"] == alarm_id, "迟到值改写告警")
    send(-2, 26)
    send(-1, 25.9)
    require(point()["activeId"] == alarm_id and point()["consecutive"] == 2, "恢复未满三次")
    alarm_path = f"/monitor/alarms/{alarm_id}"

    def alarm():
        return one(patrol.call("/monitor")["alarms"], id=alarm_id)

    qa.call(alarm_path, {"action": "ack"}, expect=(403,))
    patrol.call(alarm_path, {"action": "check", "note": "提前核查"}, expect=(409,))
    patrol.call(alarm_path, {"action": "ack"})
    require(alarm()["acknowledgedBy"] == "patrol" and not alarm()["restoredAt"], "确认误改恢复状态")
    description = "循环泵流量下降，现场复核 " + batch
    number = patrol.call("/work-orders", dict(deviceCode="P-01", category="运行异常",
                         description=description, priority="普通", estimate=0))["result"]
    decision = dict(action="link", deviceCode="P-01", orderNo=number, note=description)
    patrol.call(alarm_path, dict(decision, deviceCode="T-02"), expect=(409,))
    for _ in range(2):
        require(patrol.call(alarm_path, decision)["result"] == number, "重复关联未返回原单")
    require(alarm()["orderNo"] == number and alarm()["conclusion"] == description, "核查与工单关联失败")
    pending = chief.call(stats)
    require(pending["created"] == initial["created"] + 1 and pending["failed"] == initial["failed"],
            "告警重复建单或待审核工单误计故障")
    send(0, 25.8)
    recovered = point()
    require(recovered["activeId"] is None and recovered["latest"] == 25.8 and recovered["state"] == "正常",
            "连续正常三次后未恢复")
    event = alarm()
    require(event["restoredAt"] == anchor and event["peak"] == 26.5 and event["revision"] == 1,
            "恢复时刻、峰值或规则版本错误")
    readings = chief.call(history)["samples"]
    require(len(readings) == 8 and sum(1 for r in readings if r["applied"]) == 7, "历史与采纳数量错误")
    order = one(chief.rows("orders"), no=number)
    require(order["status"] == "待审核", "告警恢复替代了工单办理")
    chief.call(f"/work-orders/{order['id']}/actions", dict(action="审核通过", note="核查属实",
               version=order["version"], round=order["reviewRound"]))
    require(one(chief.rows("orders"), no=number)["status"] == "待派单", "工单审核未生效")
    final = chief.call(stats)
    public = summary.call(stats)
    approved.add("P-01")
    expected = (Decimal(100 * len(approved)) / initial["devices"]).quantize(Decimal("0.01"), rounding=ROUND_HALF_UP)
    require(final["failed"] == len(approved) and Decimal(str(final["faultRate"])) == expected, "故障设备去重或比例不符")
    require(final["accepted"] == initial["accepted"] and final["created"] == pending["created"], "工单趋势口径错误")
    require(sum(day["created"] for day in final["trend"]) == final["created"], "逐日统计合计不符")
    require("details" not in public and "cost" not in public and
            all(public[k] == final[k] for k in ("created", "accepted", "failed", "faultRate")), "汇总数据权限或一致性错误")
    require(not east.call("/monitor")["alarms"], "跨园区泄漏告警")
    return dict(ok=True, recorded=datetime.now(timezone.utc).isoformat(),
                scope="隔离演示库 HTTP，未启用 MQTT，通过演示采样接口回放",
                cases=["T03 端点、越限、断报、重发、迟到、恢复", "T04 核查后关联原单及重复关联",
                       "T08 故障设备去重、趋势与汇总", "T17 跨园区、岗位访问限制"],
                point="T-01", alarmId=alarm_id, orderNo=number, orderStatus="待派单",
                readings=len(readings), applied=7, alarms=1, recovered=True,
                createdDelta=final["created"]-initial["created"], acceptedDelta=final["accepted"]-initial["accepted"],
                devices=final["devices"], failed=final["failed"], faultRate=final["faultRate"])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, required=True)
    parser.add_argument("--isolated", action="store_true", required=True)
    print(json.dumps(run(parser.parse_args().port), ensure_ascii=False, indent=2))
