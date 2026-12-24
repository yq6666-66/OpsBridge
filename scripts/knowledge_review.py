"""独立演示库验证浏览器导入手册、引用打开及停用后清除。"""
import argparse
from datetime import datetime, timezone
import json
from uuid import uuid4
from playwright.sync_api import sync_playwright, expect
from smoke import Client, require


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--isolated", required=True, action="store_true")
    parser.add_argument("--port", type=int, required=True)
    args = parser.parse_args()
    require(1 <= args.port <= 65535 and args.port != 18080, "请指定独立测试端口")
    origin = f"http://127.0.0.1:{args.port}/"
    operator = Client(origin+"api/v1", "chief")
    code = "BOOK-" + uuid4().hex[:8].upper()
    keyword = "交接" + code[-4:]
    with sync_playwright() as pw:
        browser = pw.chromium.launch()
        page = browser.new_page(viewport={"width": 1366, "height": 820})
        page.set_default_timeout(20000)
        page.goto(origin, wait_until="networkidle")
        page.get_by_role("link", name="运维助手").click()
        page.get_by_role("button", name="管理手册").click()
        page.get_by_role("button", name="新增章节").click()
        page.get_by_label("手册编号").fill(code)
        page.get_by_label("手册标题").fill("复测样例")
        page.get_by_label("章节", exact=True).fill("第三章")
        page.get_by_label("可见岗位").select_option("TECH")
        page.get_by_label("检索词").fill(keyword)
        body = keyword+" 记录样例\n\n"+"交接记录完整。" * 77+"原文末尾"
        page.locator(".manual input[type=file]").set_input_files(
            {"name":"sample.md","mimeType":"text/markdown","buffer":body.encode()})
        expect(page.get_by_label("章节正文")).to_have_value(body)
        page.set_viewport_size({"width":360,"height":800})
        require(page.evaluate("document.documentElement.scrollWidth <= innerWidth"), "手册发布界面横向溢出")
        page.set_viewport_size({"width":1366,"height":820})
        page.locator(".manual input[type=checkbox]").check()
        with page.expect_response("**/api/v1/manuals") as published:
            page.get_by_role("button", name="发布章节",exact=True).click()
        saved = published.value.json()
        require(saved.get("version")==1,"章节保存失败")
        url = "/manuals/"+str(saved["id"])+"/withdraw"
        try:
            page.get_by_role("button", name="返回查询").click()
            page.locator(".account").click()
            page.locator(".switcher button").filter(has=page.get_by_text("tech",exact=True)).click()
            expect(page.locator(".account")).to_contain_text("维修员")
            page.get_by_role("link", name="运维助手").click()
            page.get_by_label("查询内容").fill(keyword)
            page.get_by_role("button",name="查询",exact=True).click()
            ref = page.locator("details").filter(has_text=code)
            ref.locator("summary").click()
            expect(ref.locator(".passage")).to_contain_text("原文末尾")
            ref.locator("summary").click()
            expect(ref.locator(".passage")).to_have_count(0)
            operator.call(url,{"version":1})
            ref.locator("summary").click()
            expect(page.get_by_role("alert")).to_contain_text("引用已失效")
            expect(page.locator("main")).not_to_contain_text("复测样例")
        finally:
            operator.call(url,{"version":1})
            browser.close()
    print(json.dumps({"at":datetime.now(timezone.utc).isoformat(),"ok":True,
                      "scope":"Chromium 自动操作，UTF-8 手册发布、授权原文与停用后清理",
                      "widths":[1366,360],"manual":code}, ensure_ascii=False, indent=2))


if __name__=="__main__":
    main()
