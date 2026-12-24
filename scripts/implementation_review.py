"""用隔离演示库验证实施中心的界面、列映射与报告下载，不代替人员签收。"""
import argparse
from datetime import datetime, timezone
import json
from uuid import uuid4
from playwright.sync_api import sync_playwright, expect
from smoke import require


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--isolated", required=True, action="store_true")
    parser.add_argument("--port", required=True, type=int)
    args = parser.parse_args()
    require(1 <= args.port <= 65535 and args.port != 18080, "请指定独立测试端口")
    base = f"http://127.0.0.1:{args.port}/"
    code = "RC8-" + uuid4().hex[:10].upper()
    with sync_playwright() as pw:
        browser = pw.chromium.launch()
        page = browser.new_page(viewport={"width": 1366, "height": 820})
        page.set_default_timeout(12000)
        require(page.request.get(base + "api/v1/session").json()["demo"], "须使用演示库")
        page.goto(base, wait_until="networkidle")
        page.locator(".account").click()
        page.locator(".switcher button").filter(has=page.get_by_text("admin", exact=True)).click()
        page.get_by_role("link", name="实施中心").click()
        expect(page.get_by_role("heading", name="当前范围核对")).to_be_visible()
        page.get_by_role("button", name="字段映射").click()
        page.get_by_label("目标模板").select_option("PART")
        page.get_by_label("来源数据").fill("类别\t物料号\t备件名称\t单位\t规格\n耗材\t" + code + "\t测试耗材\t件\tT-3")
        submit = page.get_by_role("button", name="生成预检批次")
        expect(submit).to_be_disabled()
        page.locator(".mapping select").first.select_option(label="物料号")
        expect(submit).to_be_enabled()
        page.set_viewport_size({"width": 360, "height": 800})
        require(page.evaluate("document.documentElement.scrollWidth <= innerWidth"), "字段映射横向溢出")
        page.set_viewport_size({"width": 1366, "height": 820})
        submit.click()
        with page.expect_response("**/api/v1/implementation/mapping") as preview:
            page.get_by_role("button", name="开始预检").click()
        result = preview.value.json()
        require(result["status"] == "READY", "来源列重排未生成有效批次")
        page.get_by_role("link", name="前往最近批次确认导入").click()
        page.locator(".entry").filter(has_text=result["batchId"]).click()
        page.get_by_role("button", name="确认导入").click()
        with page.expect_response("**/api/v1/imports/*/commit") as commit:
            page.get_by_role("dialog").get_by_role("button", name="确认导入").click()
        voucher = commit.value.json()["voucherNos"][0]
        page.get_by_role("link", name="实施中心").click()
        with page.expect_download() as downloaded:
            page.get_by_role("button", name="导出核对报告").click()
        report = downloaded.value.path().read_text(encoding="utf-8-sig")
        require(voucher in report and result["batchId"] in report and "不代表业务签收" in report, "报告内容与批次不符")
        browser.close()
    print(json.dumps({"at": datetime.now(timezone.utc).isoformat(), "ok": True, "widths": [1366, 360],
                      "scope": "Chromium 界面自动操作与文本报告核对", "batch": result["batchId"],
                      "voucher": voucher}, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
