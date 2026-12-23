"""Read-only walkthrough on the local demonstration site. Requires Playwright Chromium."""
import argparse
import json
from pathlib import Path
from playwright.sync_api import sync_playwright,expect

parser=argparse.ArgumentParser()
parser.add_argument("--port",required=True,type=int)
parser.add_argument("--out",type=Path,required=True)
args=parser.parse_args()
args.out.mkdir(exist_ok=True,parents=True)
base=f"http://127.0.0.1:{args.port}/"
errors=[]
checks=[]
with sync_playwright() as pw:
    browser=pw.chromium.launch()
    page=browser.new_page(viewport={"width":1440,"height":900})
    page.set_default_timeout(15000)
    page.on("pageerror",lambda err:errors.append(str(err)))
    page.on("response",lambda r: errors.append(r.url.split("?")[0]+" "+str(r.status)) if r.status>=400 else None)
    assert page.request.get(base+"api/v1/session").json()["demo"]
    page.goto(base,wait_until="networkidle")
    page.locator(".account").wait_for()
    for role,routes in {
        "chief":"home tasks orders inbox devices picks stock assets materials monitor screen map assistant",
        "admin":"scope integration imports users audit dict",
        "patrol":"tasks devices monitor",
        "tech":"materials assistant",
        "store":"stock materials",
        "qa":"accept",
        "summary":"screen"
    }.items():
        if role!="chief":
            page.locator(".account").click()
            page.locator(".switcher button").filter(has=page.get_by_text(role,exact=True)).click()
            page.wait_for_load_state("networkidle")
        title={"chief":"运维主管","admin":"系统管理员","patrol":"巡检员","tech":"维修员","store":"仓管员","qa":"验收员","summary":"汇总查看"}[role]
        expect(page.locator(".account")).to_contain_text(title,timeout=15000)
        for route in routes.split():
            page.goto(base+"#/"+route)
            page.wait_for_timeout(320)
            page.wait_for_load_state("networkidle")
            expect(page.locator(".account")).to_contain_text(title)
            if route=="assistant":
                page.locator(".kb form button").click()
                page.locator(".kb details").first.wait_for()
            for width,height in ((1440,900),(360,800)):
                page.set_viewport_size(dict(width=width,height=height))
                page.wait_for_timeout(240)
                body=page.locator("main").inner_text()
                overflow=page.evaluate("document.documentElement.scrollWidth-innerWidth")
                if not body.strip() or "该岗位没有此入口" in body or "服务暂不可用" in body or overflow>1:
                    errors.append(f"{role}/{route}/{width} overflow={overflow} {body[:50]}")
                page.screenshot(path=args.out/f"{role}-{route}-{width}.png")
                checks.append([role,route,width,overflow])
            page.set_viewport_size(dict(width=1440,height=900))
    browser.close()
print(json.dumps(dict(browser="Chromium",checks=checks,errors=errors),ensure_ascii=False,indent=2))
if errors:raise SystemExit(1)
