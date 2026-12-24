"""真实 Chromium 自动操作，在隔离演示库收发三件滤芯。中断后用 --resume 接续同一单。"""
from argparse import ArgumentParser
from datetime import datetime, timezone
import json
from pathlib import Path
from playwright.sync_api import sync_playwright, expect
from smoke import Client, one, require


def main():
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, required=True)
    parser.add_argument("--isolated", action="store_true", required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--resume", type=int)
    args = parser.parse_args()
    require(1 <= args.port <= 65535 and args.port not in (18080,18081), "请使用独立演示端口")
    args.out.mkdir(parents=True, exist_ok=True)
    base = f"http://127.0.0.1:{args.port}/"
    store,chief,east = [Client(base+"api/v1", name) for name in ("store","chief","eaststore")]
    part = "SP-003"

    def qty(client, wh):
        return sum(b["qty"] for b in client.call("/materials")["balances"]
                   if b["partCode"] == part and b["warehouse"] == wh)

    def transfers():
        return [row for row in chief.call("/supply")["transfers"] if row["partCode"] == part
                and row["source"] == "WH01" and row["target"] == "WH03" and row["qty"] == 3]

    if args.resume is None:
        require(not transfers() and qty(store,"WH01")==12 and qty(east,"WH03")==0,
                "须从标准演示库存开始，无需重复申请")
    result = {"at":datetime.now(timezone.utc).isoformat(), "scope":"Chromium 浏览器模拟分岗，非现场人员或真机验收",
              "part":part, "steps":[], "mobileOverflowPx":{}, "observations":[]}

    with sync_playwright() as pw:
        browser = pw.chromium.launch()
        p=browser.new_page(viewport={"width":1366,"height":850})
        p.set_default_timeout(8500)
        p.goto(base,wait_until="networkidle")

        def save(name):
            p.screenshot(path=args.out/(name+".png"),full_page=True)

        def mobile(name):
            p.set_viewport_size({"width":360,"height":800})
            overflow = p.evaluate("document.documentElement.scrollWidth-innerWidth")
            result["mobileOverflowPx"][name]=overflow
            save(name)
            p.set_viewport_size({"width":1366,"height":850})

        def session(name):
            if p.request.get(base+"api/v1/session").json()["user"]["username"]!=name:
                p.locator(".account").click()
                p.locator(".switcher button").filter(has=p.get_by_text(name,exact=True)).click()
                p.wait_for_load_state("networkidle")
            p.get_by_role("link",name="仓储与核算").click()
            p.get_by_role("button",name="跨园调拨",exact=True).click()
            p.locator(".supply .summary").wait_for()

        def button(node,name):
            return node.get_by_role("button",name=name,exact=True)

        try:
            if args.resume is None:
                session("store")
                expect(p.get_by_label("当前仓库")).to_have_value("WH01")
                form = p.locator(".supply form")
                field = form.get_by_label("发货库存")
                options = field.locator("option").all_text_contents()
                option = next(x for x in options if "滤芯" in x)
                if part not in option:
                    result["observations"].append("发货库存和单据只显示品名，未显示物料编码")
                field.select_option(label=option)
                expect(form.get_by_label("调入仓")).to_have_value("WH03")
                form.get_by_label("数量",exact=True).fill("3")
                mobile("application")
                with p.expect_response("**/api/v1/supply/transits") as reply:
                    button(form,"申请调拨").click()
                require(reply.value.ok,"申请失败")
                tid=one(transfers(),status="待审批")["id"]
                result["steps"].append("主园仓管申请 3 件")
            else:
                tid=args.resume
                result["resumed"]=True
            result["id"]=tid
            path="/supply/transits/"+str(tid)
            card = p.locator(".supply article").filter(has_text=f"DB-{tid} ·")

            def state():
                return one(transfers(),id=tid)["status"]

            if state()=="待审批":
                session("chief")
                button(card,"批准").click()
                expect(card.locator(".tag")).to_have_text("待发货")
                require(qty(store,"WH01")==12,"审批更改库存")
                result["steps"].append("主管审批，主仓仍为 12 件")
            if state()=="待发货":
                session("store")
                button(card,"发货").click()
                button(p.get_by_role("dialog"),"取消").click()
                expect(card.locator(".tag")).to_have_text("待发货")
                require(qty(store,"WH01")==12,"取消发货后库存变化")
                result["steps"].append("取消发货未扣库存")
                button(card,"发货").click()
                button(p.get_by_role("dialog"),"发货").click()
                expect(card.locator(".tag")).to_have_text("在途")
                require(qty(store,"WH01")==9 and qty(east,"WH03")==0,"待收期间账实不符")
                expect(button(card,"签收")).to_have_count(0)
                result["steps"].append("主园发出 3 件，主仓 9 件，东园可用 0 件，发货人无签收入口")
            session("eaststore")
            expect(p.get_by_label("当前仓库")).to_have_value("WH03")
            result["steps"].append("从"+("首页" if args.resume else "发货页面")+"切换东园仓管")
            p.set_viewport_size({"width":360,"height":800})
            if state()=="在途":
                receipt=card.get_by_label("本次实收")
                receipt.fill("4")
                button(card,"签收").click()
                expect(p.locator(".supply [role=alert]")).to_contain_text("实收数量超出未结范围")
                result["steps"].append("超收 1 件被拦截")
                receipt.fill("2")
                button(card,"签收").click()
                expect(p.locator(".supply [role=alert]")).to_contain_text("请填写差异原因")
                require(qty(east,"WH03")==0,"异常提交后库存异常")
                result["steps"].append("少收未填原因被拦截")
                save("empty-reason")
                if p.locator(".supply [role=alert]").bounding_box()["y"]<0:
                    result["observations"].append("移动端少收提示位于当前视口上方")
                card.get_by_label("办理说明").fill("箱内少一件，待补送")
                button(card,"签收").click()
                expect(card.locator(".tag")).to_have_text("差异待查")
                result["steps"].append("360 像素宽度完成短收")
            if state()=="差异待查":
                expect(card).to_contain_text("冻结 1 件")
                expect(card).not_to_contain_text("¥")
                button(card,"办理记录").click()
                expect(card.locator(".history")).to_contain_text("箱内少一件")
                require(qty(east,"WH03")==2,"短收可用数量错误")
                require(len(east.call(path))==4,"办理记录不唯一")
                result["steps"].append("东园可用 2 件，冻结 1 件，办理记录 4 条，无金额展示")
                position=button(card,"补收").evaluate("el=>getComputedStyle(el.parentElement).position")
                result["mobileActionPosition"]=position
                if position=="fixed":
                    result["observations"].append("短收操作栏固定到底部，会遮挡单据且多单重叠")
                mobile("difference")
                p.set_viewport_size({"width":360,"height":800})
                expect(card.get_by_label("本次实收")).to_have_value("1")
                button(card,"补收").click()
                expect(card.locator(".tag")).to_have_text("已签收")
                result["steps"].append("东园补收最后 1 件")
            button(card,"办理记录").click()
            expect(card.locator(".history")).to_contain_text("补收")
            mobile("received")
            events=east.call(path)
            result.update(actions=[e["action"] for e in events],source=qty(store,"WH01"),
                          target=qty(east,"WH03"),status=state())
            require(result["source"]==9 and result["target"]==3 and result["status"]=="已签收" and len(events)==5,
                    "结算结果异常")
            result["flowCompleted"]=True
            result["ok"]=all(v==0 for v in result["mobileOverflowPx"].values()) and not result["observations"]
        except Exception:
            save("unexpected")
            raise
        finally:
            (args.out/"supply-review.json").write_text(json.dumps(result,ensure_ascii=False,indent=2), encoding="utf-8")
            browser.close()
    print(json.dumps(result,ensure_ascii=False,indent=2))
    require(result["ok"],"界面走查仍有偏差，详见 observations 和 mobileOverflowPx")


if __name__=="__main__":
    main()
