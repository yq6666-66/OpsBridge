"""Cross-tab logout, old notifications and disabled categories in a throwaway local demo."""
import argparse
from datetime import datetime, timezone
import json
from uuid import uuid4
from playwright.sync_api import sync_playwright, expect
from smoke import Client, one, require
parser=argparse.ArgumentParser()
parser.add_argument("--isolated",required=True,action="store_true")
parser.add_argument("--port",required=True,type=int)
port=parser.parse_args().port
require(1<=port<=65535 and port!=18080,"只在隔离实例运行")
base=f"http://127.0.0.1:{port}/"
chief,patrol,admin=[Client(base+"api/v1",name) for name in ("chief","patrol","admin")]
category="停用验证"+uuid4().hex[:7]
admin.call("/categories",dict(name=category,enabled=True))
data=dict(deviceCode="P-01",description=category+"异常",category=category)
no=patrol.call("/work-orders",data)["result"]
row=one(chief.rows("orders"),no=no)
oid=row["id"]
path=f'/work-orders/{oid}/actions'
admin.call("/categories",dict(name=category,enabled=False))
patrol.call("/work-orders",data,expect=(409,))
with sync_playwright() as pw:
    b=pw.chromium.launch()
    ctx=b.new_context()
    first=ctx.new_page()
    first.goto(base,wait_until="networkidle")
    expect(first.locator(".account")).to_contain_text("运维主管")
    second=ctx.new_page()
    second.goto(base+"#/orders",wait_until="networkidle")
    second.get_by_role("button",name="提交报修",exact=True).last.click()
    dialog=second.locator("dialog[open]")
    options=dialog.get_by_label("故障分类").locator("option").all_text_contents()
    require(category not in options and "其他" in options,"停用分类仍可选")
    second.reload(wait_until="networkidle")
    second.locator("button.entry").filter(has_text=data["description"]).first.click()
    expect(second.locator("main")).to_contain_text(category)
    second.get_by_role("button",name="审核通过",exact=True).click()
    expect(dialog).to_be_visible()
    first.locator(".account").click()
    first.get_by_text("退出登录",exact=True).click()
    first.wait_for_load_state("networkidle")
    stamp=datetime.now(timezone.utc).isoformat()
    with second.expect_response(lambda r:r.url.endswith(path)) as captured:
        dialog.locator("button[type=submit]").click()
    result=captured.value
    require(result.status in (401,403),"已注销用户提交成功")
    rid=result.headers.get("x-request-id")
    require(bool(rid),"拒绝记录缺少请求号")
    audit=one(admin.rows("audit"),requestId=rid,status=result.status)
    require(audit["route"].endswith(path),"拒绝记录不对应原单")
    one(chief.rows("orders"),id=oid,status="待审核",category=category,version=1)
    body=dict(action="审核通过",note="复核",version=1)
    chief.call(path,body)
    chief.call(path,body,expect=(409,))
    clean=b.new_page()
    clean.goto(base,wait_until="networkidle")
    clean.goto(base+"#/inbox",wait_until="networkidle")
    old=clean.locator(".entry").filter(has_text=no).filter(has_text="待审核")
    expect(old).to_contain_text("已办结")
    old.click()
    expect(clean.locator("main .heading")).to_contain_text("待派单")
    expect(clean.get_by_role("button",name="审核通过",exact=True)).to_have_count(0)
    one(chief.rows("inbox"),orderId=oid,done=False)
    one(chief.rows("events"),orderId=oid,action="审核通过")
    b.close()
print(json.dumps(dict(ok=True,order=no,category=category,newOptions=options,logout=stamp,denied=audit,
    oldMessage="已办结",orderStatus="待派单",approvalEvents=1,openTasks=1),ensure_ascii=False,indent=2))
