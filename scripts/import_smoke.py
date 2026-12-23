"""Requires python -m pip install requests. Only run against an isolated demo DB."""
import argparse
from io import BytesIO
import json
from uuid import uuid4
from zipfile import ZipFile
from xml.etree import ElementTree
import requests


def check(condition, message):
    if not condition:
        raise RuntimeError(message)


def workbook(binary):
    with ZipFile(BytesIO(binary)) as file:
        check(file.testzip() is None, "工作簿损坏")
        sheet = ElementTree.fromstring(file.read("xl/worksheets/sheet1.xml"))
        return len(sheet.findall(".//{*}row"))


def execute(port):
    api = f"http://127.0.0.1:{port}/api/v1"

    def login(user):
        session = requests.Session()
        session.trust_env = False
        who = session.get(api+"/session", timeout=10).json()
        check(who["demo"], "仅限演示库")
        res = session.post(api+"/login", data=dict(username=user, password="local-demo"),
                           headers={"X-CSRF-TOKEN": who["csrf"]}, timeout=10)
        res.raise_for_status()
        session.headers["X-CSRF-TOKEN"] = session.get(api+"/session", timeout=10).json()["csrf"]
        return session

    admin, store = login("admin"), login("store")
    check(store.get(api+"/imports", timeout=10).status_code == 403, "仓管不应读取导入记录")
    facts = []
    for kind in ["DEVICE", "PART", "OPENING"]:
        content = admin.get(api+"/imports/templates/"+kind+"?sample=true", timeout=10).content
        check(workbook(content) >= 2, "缺少示例数据")

        def preview():
            res = admin.post(api+"/imports/preview", data=dict(templateType=kind, templateVersion=1),
                             files={"file": ("sample.xlsx", content)}, timeout=15)
            res.raise_for_status()
            return res.json()

        batch = preview()
        check(batch["status"] == "READY", "样例预检失败或已导入，请使用新库")
        route = api+"/imports/"+batch["batchId"]
        payload = {"version": batch["version"]}
        saved = admin.post(route+"/commit", json=payload, timeout=15).json()
        check(saved["status"] == "COMMITTED", "确认失败")
        check(saved == admin.post(route+"/commit", json=payload, timeout=15).json(), "重复确认产生新结果")
        check(workbook(admin.get(route+"/export", timeout=15).content) >= 2, "入账明细缺失")
        bad = preview()
        check(bad["status"] == "INVALID" and bad["errorCount"] == 1, "重复数据未拒绝")
        err = api+"/imports/"+bad["batchId"]+"/errors"
        check(workbook(admin.get(err, timeout=15).content) >= 2, "错误报告未返回")
        check(store.get(err, timeout=15).status_code == 403, "仓管不应下载错误报告")
        facts.append(dict(type=kind, committed=saved["rowCount"], rejected=bad["errorCount"],
                          retryUnchanged=True, export=True, errorWorkbook=True, denied=True))
    # An independent bin is used so that the opening balance can be checked separately.
    key = {"Idempotency-Key": str(uuid4())}
    item = dict(partCode="SP-IMP01", bin="B01", qty=3, price=10)
    res = store.post(api+"/receipts", json=item, headers=key, timeout=10)
    res.raise_for_status()
    check(res.json() == store.post(api+"/receipts", json=item, headers=key, timeout=10).json(), "入库凭证改变")
    check(store.post(api+"/receipts", json=dict(item,qty=4),headers=key,timeout=10).status_code == 409,
          "不同内容重复使用标识")
    ws = store.get(api+"/workspace",timeout=10).json()
    bins = {s["bin"]:s["qty"] for s in ws["stock"] if s["partCode"]=="SP-IMP01"}
    check(bins=={"A01":3,"B01":3},"期初或独立入库数量不符")
    check(len([r for r in ws["ledger"] if r["partCode"]=="SP-IMP01"])==2, "意外重复记账")
    return dict(ok=True, batches=facts, stock=bins, ledgerEntries=2, changedPayloadRejected=True)


if __name__=="__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--port",required=True,type=int)
    parser.add_argument("--isolated",required=True,action="store_true")
    print(json.dumps(execute(parser.parse_args().port),ensure_ascii=False,indent=2))
