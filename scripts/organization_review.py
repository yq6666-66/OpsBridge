"""Read-only Chromium checks of a seeded demo; no grants, orders or posts are submitted."""
import argparse
from datetime import datetime, timezone
import json
from playwright.sync_api import sync_playwright,expect
from smoke import Client,require


def run(port):
    require(1<=port<=65535 and port!=18080,"仅允许隔离演示库")
    base=f"http://127.0.0.1:{port}/"
    orders=Client(base+'api/v1','chief').rows("orders")
    order=next(r for r in orders if r["status"]=='维修中' and r['assignee']=='tech')
    checks=[]
    with sync_playwright() as pw:
        browser=pw.chromium.launch()
        page=browser.new_page(viewport={"width":1366,"height":800})
        page.set_default_timeout(15000)
        errors=[]
        page.on("pageerror",lambda e:errors.append(str(e)))
        page.on("response",lambda r:errors.append(str(r.status)) if r.status>=400 else None)

        def check(label):
            for width in (1366,360):
                page.set_viewport_size({"width":width,"height":800})
                overflow=page.evaluate("document.documentElement.scrollWidth-innerWidth")
                checks.append([label,width,overflow])
                require(overflow<2,label+" 页面横向溢出")
            page.set_viewport_size({"width":1366,"height":800})

        page.goto(base,wait_until="networkidle")
        page.goto(base+"#/orders/"+str(order["id"]))
        page.get_by_role("heading",name="审批与协作").wait_for()
        page.get_by_label("协作人员").select_option("tech2")
        page.get_by_label("协作要求").fill("联调回归人员选择")
        check("主管选择协作员")
        page.locator(".account").click()
        page.locator(".switcher button").filter(has=page.get_by_text("admin",exact=True)).click()
        expect(page.locator(".account")).to_contain_text("系统管理员")
        page.goto(base+"#/scope")
        page.get_by_role("heading",name="故障工单复审").wait_for()
        page.locator(".organization select").first.select_option("tech")
        page.get_by_role("heading",name="在办单据").wait_for()
        check("调岗查看在办")
        page.get_by_role("button",name="部门与岗位").click()
        page.get_by_label("基础角色").select_option("STORE")
        page.get_by_label("所在园区").select_option("EAST")
        page.locator(".organization select").filter(has_text="WH03").select_option(label="WH03")
        check("东园岗位配置")
        require(not errors,"浏览器或接口错误")
        browser.close()
    return dict(at=datetime.now(timezone.utc).isoformat(),browser="Chromium",readonly=True,checks=checks)


if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("--port",type=int,required=True)
    parser.add_argument("--isolated",action="store_true",required=True)
    print(json.dumps(run(parser.parse_args().port),ensure_ascii=False,indent=2))
