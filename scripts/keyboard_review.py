"""Approve a fresh synthetic order with the keyboard on a dedicated demo instance."""
import argparse,json
from uuid import uuid4
from playwright.sync_api import sync_playwright,expect
from smoke import Client, one
from pathlib import Path

cli=argparse.ArgumentParser()
cli.add_argument("--isolated",required=True,action="store_true")
cli.add_argument("--port",type=int,required=True)
cli.add_argument("--out",type=Path,required=True)
args=cli.parse_args()
args.out.mkdir(exist_ok=True,parents=True)
base=f"http://127.0.0.1:{args.port}"
user=Client(base+"/api/v1","patrol")
number=user.call("/work-orders",dict(deviceCode="P-01",description="键盘演练 "+uuid4().hex[:6],category="其他"))["result"]
oid=one(user.rows("orders"),no=number)["id"]
with sync_playwright() as pw:
    b=pw.chromium.launch()
    page=b.new_page(viewport=dict(width=1280,height=800))
    page.goto(base+"/#/orders/"+str(oid),wait_until="networkidle")
    approve=page.locator(".actions").get_by_role("button",name="审核通过",exact=True)
    expect(approve).to_be_visible()
    def tab_to(loc):
        for i in range(80):
            if loc.evaluate("e=>e===document.activeElement"):
                return i
            page.keyboard.press("Tab")
        raise RuntimeError("无法用 Tab 到达控件")
    n=tab_to(approve)
    page.keyboard.press("Enter")
    modal=page.locator("dialog[open]")
    expect(modal).to_be_visible()
    for _ in range(7):
        page.keyboard.press("Tab")
        assert page.evaluate("document.activeElement===document.body||!!document.activeElement.closest('dialog')")
    page.keyboard.press("Escape")
    expect(approve).to_be_focused()
    page.keyboard.press("Enter")
    expect(modal).to_be_visible()
    k=tab_to(modal.locator("button[type=submit]"))
    page.screenshot(path=args.out/"approval.png")
    page.keyboard.press("Enter")
    expect(modal).to_have_count(0)
    expect(page.locator(".heading")).to_contain_text("待派单")
    assert one(user.rows("orders"),no=number)["status"]=="待派单"
    page.set_viewport_size(dict(width=640,height=480))
    expect(page.locator(".heading")).to_contain_text(number)
    overflow=page.evaluate("document.documentElement.scrollWidth-innerWidth")
    page.screenshot(path=args.out/"narrow.png")
    assert overflow<=1
    print(json.dumps(dict(order=number,tabsToApprove=n,escapedAndReturned=True,tabsToSubmit=k,
                          status="待派单",width=640,overflow=overflow),ensure_ascii=False,indent=2))
    b.close()
