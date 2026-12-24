"""对隔离库执行本地手册题集、版本与访问边界检查，原始正文不进入报告。"""
import argparse
import json
import time
from datetime import datetime, timezone
from uuid import uuid4
from smoke import Client, require


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--isolated", required=True, action="store_true")
    parser.add_argument("--port", required=True, type=int)
    parser.add_argument("--expect-offline", action="store_true")
    args = parser.parse_args()
    require(1 <= args.port <= 65535 and args.port != 18080, "请指定独立测试端口")
    base = f"http://127.0.0.1:{args.port}/api/v1"
    chief, scoped, tech, patrol, east, store = [Client(base, role) for role in ("chief","chief2","tech","patrol","east","store")]
    observations = []
    questions = [
        ("水泵流量不足", "OB-M01 §2"),
        ("循环泵供水偏低", "OB-M01 §2"),
        ("密封渗漏", "OB-M01 §2"),
        ("恒温机温差过大", "OB-M02 §3"),
        ("水温突变", "OB-M02 §3"),
        ("液位传感器断报", "OB-M03 §1"),
        ("水位跳变", "OB-M03 §1"),
        ("砂缸压差升高", "OB-M04 §4"),
        ("过滤器滤芯", "OB-M04 §4"),
        ("增氧风机振动", "OB-M05 §2"),
        ("月球车故障", None),
        ("食堂菜单", None),
    ]

    def ask(who, query, task="查手册"):
        return who.call("/assistant", {"task":task, "query":query})

    for question, expected in questions:
        start = time.perf_counter()
        response = ask(chief, question)
        refs = response["sources"]
        citation = refs[0]["id"] if refs else ""
        matched = bool(refs) and citation.startswith(expected) and refs[0]["excerpt"] in response["answer"] if expected else (
                not refs and "证据不足" in response["answer"])
        observations.append({"question":question, "expected":expected, "citation":citation, "correct":matched,
                             "engine":response["engine"], "ms":round((time.perf_counter()-start)*1000)})

    code = "TEST-" + uuid4().hex[:8].upper()
    draft = {"area":"B区", "code":code, "title":"交接卡", "section":"第 2 节",
             "audience":"TECH", "keywords":"蓝湾 指示灯", "content":"登记蓝湾表计读数。", "authorized":True}
    tech.call("/manuals", draft, expect=(403,))
    scoped.call("/manuals", draft, expect=(403,))
    chief.call("/manuals", {**draft, "authorized":False}, expect=(409,))
    chief.call("/manuals", {**draft, "content":"联系人：张三"}, expect=(409,))
    store.call("/assistant", {"task":"查手册","query":code}, expect=(403,))
    first = chief.call("/manuals", draft)
    doc = "/manuals/" + str(first["id"])
    current = first["version"]
    leaked = 0
    try:
        initial = ask(tech,"蓝湾表计指示灯")
        require(any(ref["id"].startswith(code) and draft["content"] in ref["excerpt"] for ref in initial["sources"]), "新章节检索失败")
        require(tech.call(doc+"/1")["content"] == draft["content"], "原文不符")
        for forbidden in (patrol, scoped, east):
            forbidden.call(doc+"/1", expect=(403,))
            if code in json.dumps(ask(forbidden,"蓝湾表计指示灯"), ensure_ascii=False):
                leaked += 1
        revised = {**draft, **first, "content":"记录蓝湾指示灯状态，交接给值班员。", "audience":"PATROL"}
        current = chief.call("/manuals", revised)["version"]
        require(current == 2, "修订号不连续")
        chief.call("/manuals", revised, expect=(409,))
        chief.call(doc+"/withdraw", {"version":1}, expect=(409,))
        tech.call(doc+"/1", expect=(403,))
        tech.call(doc+"/2", expect=(403,))
        if code in json.dumps(ask(tech,"蓝湾表计指示灯"), ensure_ascii=False):
            leaked += 1
        require(patrol.call(doc+"/2")["content"] == revised["content"], "授权版本不符")
        require(any(ref["id"].startswith(code) and ref["version"]==2 for ref in ask(patrol,"蓝湾表计指示灯")["sources"]), "版本未更新")
    finally:
        chief.call(doc+"/withdraw", {"version":current})
    patrol.call(doc+"/2", expect=(403,))
    if code in json.dumps(ask(patrol,"蓝湾表计指示灯"), ensure_ascii=False):
        leaked += 1
    result = ask(chief,"水温升高","报修草稿")
    if args.expect_offline:
        require("降级" in result["engine"] and "已关闭" in result["answer"] and result["sources"],"离线时未正确停用草稿")
    cited = [v for v in observations if v["expected"]]
    abstain = [v for v in observations if not v["expected"]]
    passed = all(v["correct"] for v in observations) and leaked == 0
    print(json.dumps({
        "at":datetime.now(timezone.utc).isoformat(), "ok":passed, "scope":"固定样例手册检索、引用与授权，非开放场景生成质量",
        "topCitation":{"count":len(cited),"correct":sum(v["correct"] for v in cited)},
        "insufficient":{"count":len(abstain),"correct":sum(v["correct"] for v in abstain)},
        "forbiddenSearches":5, "leaks":leaked, "draftEngine":result["engine"], "observations":observations
    }, ensure_ascii=False, indent=2))
    require(passed,"题集存在偏差")


if __name__=="__main__":
    main()
