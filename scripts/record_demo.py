"""Record a real browser session against a fresh local OpsBridge demo seed.

Run: python scripts/record_demo.py --base http://127.0.0.1:18104
Dependencies: Playwright Chromium + video support, ffmpeg with libass, ffprobe.
The run consumes the P-01 inspection task and one SP-001 in that demo instance.
No database writes or injected UI content. Burned-in captions use the recorder's clock.
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path
import subprocess
import tempfile
import time
from urllib.parse import urlsplit

from playwright.sync_api import sync_playwright, expect

ROOT = Path(__file__).resolve().parents[1]
OUTPUT = ROOT / "docs" / "evidence" / "demo-v3-candidate.mp4"
SIZE = {"width": 1440, "height": 720}
CASE = "循环水泵轴封处持续渗水"
ROLES = dict(chief="运维主管", patrol="巡检员", tech="维修员", store="仓管员", qa="验收员", lead="运维负责人")


def check(ok, message):
    if not ok:
        raise RuntimeError(message)


def timestamp(t):
    value = round(t * 100)
    return f"{value // 360000}:{value // 6000 % 60:02}:{value // 100 % 60:02}.{value % 100:02}"


def captions(directory, scenes, length):
    lines = ["""[Script Info]
ScriptType: v4.00+
PlayResX: 1440
PlayResY: 810
WrapStyle: 2

[V4+ Styles]
Format: Name,Fontname,Fontsize,PrimaryColour,SecondaryColour,OutlineColour,BackColour,Bold,Italic,Underline,StrikeOut,ScaleX,ScaleY,Spacing,Angle,BorderStyle,Outline,Shadow,Alignment,MarginL,MarginR,MarginV,Encoding
Style: Story,Microsoft YaHei,31,&H00FCFBF4,&H00000000,&H00000000,&H00000000,-1,0,0,0,100,100,0,0,1,0,0,1,34,20,11,1
Style: Part,Microsoft YaHei,21,&H00FAD061,&H00000000,&H00000000,&H00000000,-1,0,0,0,100,100,0,0,1,0,0,1,34,20,53,1
Style: Label,Microsoft YaHei,19,&H00E8CFBB,&H00000000,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,0,0,3,20,34,54,1

[Events]
Format: Layer,Start,End,Style,Name,MarginL,MarginR,MarginV,Effect,Text"""]
    for i, (start, title, text) in enumerate(scenes):
        stop = scenes[i+1][0] if i+1 < len(scenes) else length
        for style, body in [("Story", text), ("Part", f"{i+1:02}  /  {title}"),
                            ("Label", "OpsBridge   V3.0 候选版    ·    本地模拟数据    ·    现场作业跳时演示")]:
            lines.append(f"Dialogue: 0,{timestamp(start)},{timestamp(stop)},{style},,0,0,0,,{body}")
    (directory / "demo.ass").write_text("\n".join(lines), encoding="utf-8-sig")


def duration(path):
    return float(subprocess.check_output([
        "ffprobe", "-v", "error", "-show_entries", "format=duration", "-of", "csv=p=0", str(path)
    ], text=True).strip())


def render(directory, raw, scenes, output):
    length = duration(raw)
    check(180 <= length <= 300, f"Unexpected raw length {length}")
    captions(directory, scenes, length)
    mp4 = directory / "final.mp4"
    subprocess.run([
        "ffmpeg", "-nostdin", "-loglevel", "error", "-i", str(raw), "-an",
        "-vf", "pad=1440:810:0:0:color=0x0B223C,ass=demo.ass",
        "-c:v", "libx264", "-threads", "3", "-preset", "veryfast", "-crf", "17",
        "-maxrate", "1200k", "-bufsize", "2400k", "-pix_fmt", "yuv420p", "-movflags", "+faststart",
        str(mp4)
    ], cwd=directory, check=True)
    seconds = duration(mp4)
    check(180 <= seconds <= 300 and mp4.stat().st_size < 50_000_000, "Check size or duration")
    subprocess.run(["ffmpeg", "-v", "error", "-xerror", "-threads", "2", "-i", str(mp4), "-f", "null", "-"], check=True)
    output.parent.mkdir(parents=True, exist_ok=True)
    with output.open("xb") as dst, mp4.open("rb") as src:
        dst.write(src.read())
    print(f"{output} | {seconds:.2f} s | {output.stat().st_size} bytes", flush=True)


def perform(t, base, start, scenes):
    errors = []
    t.set_default_timeout(12_000)
    t.on("pageerror", lambda event: errors.append(str(event)))
    t.on("response", lambda r: errors.append((r.status, r.url)) if r.status >= 400 and "/api/" in r.url else None)
    t.goto(base + "/", wait_until="domcontentloaded")
    account = t.locator(".account")
    expect(account).to_contain_text(ROLES["chief"])
    dialog = t.locator("dialog[open]")
    main = t.locator("main")
    due = start

    def beat(title, text, seconds=8):
        nonlocal due
        wait = due - time.monotonic()
        if wait > 0:
            t.wait_for_timeout(wait * 1000)
        at = time.monotonic()
        due = at + seconds
        scenes.append((at - start if scenes else 0, title, text))
        print(f"{at-start:6.2f}  {title}  {text}", flush=True)

    def click(label):
        t.get_by_role("button", name=label, exact=True).last.click()
        t.wait_for_timeout(360)

    def nav(name):
        t.goto(base + "/#/" + name, wait_until="domcontentloaded")
        t.wait_for_timeout(500)

    def role(name):
        account.click()
        button = t.locator(".switcher button").filter(has=t.get_by_text(name, exact=True))
        button.click()
        expect(account).to_contain_text(ROLES[name])
        t.wait_for_load_state("networkidle")
        t.wait_for_timeout(420)

    def submit(note=None):
        if note:
            dialog.locator("textarea").fill(note)
            t.wait_for_timeout(2050)
        else:
            t.wait_for_timeout(1300)
        dialog.locator("button[type=submit]").click()
        expect(dialog).to_have_count(0)
        t.wait_for_timeout(750)

    def target(name):
        role(name)
        nav("orders")
        row = t.locator("button.entry").filter(has_text=CASE)
        expect(row).to_have_count(1)
        row.click()
        expect(main.locator(".heading h1")).to_contain_text(CASE)
        t.wait_for_timeout(750)
        return main.locator(".heading .sub").inner_text().split()[0]

    def act(label, status, note=None):
        click(label)
        submit(note)
        expect(main.locator(".heading h1")).to_contain_text(status)

    beat("场景  ·  澜湾海洋馆", "一次循环水泵渗漏，如何追踪到工单、出库凭证和最终费用？")
    beat("巡检员  ·  任务清单", "切换到巡检员，找到 A 区的 P-01 循环水泵。")
    role("patrol")
    nav("tasks")
    task = t.locator(".entry").filter(has_text="P-01").filter(has_text="执行巡检")
    expect(task).to_have_count(1)
    task.scroll_into_view_if_needed()
    beat("巡检员  ·  现场核对", "演示现场手工录入设备号，核对任务后选择异常并报修。")
    task.get_by_role("button", name="执行巡检").click()
    dialog.locator("input").first.fill("P-01")
    dialog.locator("select").first.select_option(label="异常并报修")
    dialog.locator("select").last.select_option(label="紧急")
    dialog.get_by_role("spinbutton", name="预计费用（元）").fill("50")
    beat("巡检员  ·  故障报修", "记录轴封渗水，预计费用 50 元。紧急级别将触发第二人复审。")
    submit(CASE)
    beat("运维主管  ·  初审", "从工单中心打开刚才的报修记录，核对设备、优先级和报修人。")
    number = target("chief")
    print("WORK ORDER", number, flush=True)
    beat("运维主管  ·  初审结果", "主管通过初审后，工单进入待复审，派单还要等运维负责人确认。")
    act("审核通过", "待复审")
    beat("运维负责人  ·  复审", "由另一位负责人完成本轮复审，工单随后进入待派单。", 9)
    check(target("lead") == number, "Wrong order in second review")
    act("复审通过", "待派单")
    beat("运维主管  ·  派单", "把同一张工单指派给维修员 tech，系统保留审核和派单记录。", 9)
    target("chief")
    click("派单")
    dialog.locator("select").first.select_option(value="tech")
    submit()
    expect(main.locator(".heading h1")).to_contain_text("待接单")
    beat("维修员  ·  接单", "维修员先确认接单，接单时间与实际开工时间分别记录。")
    target("tech")
    act("接单", "已接单")
    beat("维修员  ·  开工", "开始维修后才可申请领料，工单状态变为维修中。", 7)
    act("开始维修", "维修中")
    beat("维修员  ·  申请备件", "申请 A01 库位的机械密封圈 1 件，核对型号和可用数量。")
    click("申请领料")
    dialog.locator('select:has(option[value="SP-001"])').select_option(value="SP-001")
    expect(dialog).to_contain_text("机械密封圈")
    t.wait_for_timeout(1800)
    submit()
    expect(main).to_contain_text("待审批")
    beat("运维主管  ·  领料审批", "主管批准领料后，单据转为待出库。此时仓库仍保有全部 3 件。", 9)
    target("chief")
    click("批准")
    submit()
    expect(main).to_contain_text("待出库")
    beat("仓管员  ·  备货", "出库前核对库存。SP-001 现有 3 件，预警下限为 2 件。")
    role("store")
    nav("stock")
    item = t.locator(".entry").filter(has_text="SP-001").first
    expect(item).to_contain_text("3 件")
    item.scroll_into_view_if_needed()
    beat("仓管员  ·  出库", "核对领料单、工单和库位，确认出库后才扣减 1 件。", 9)
    nav("orders")
    t.locator("button.entry").filter(has_text=CASE).click()
    click("确认出库")
    t.wait_for_timeout(2350)
    submit()
    issued = main.locator(".entry").filter(has_text="已出库").first
    expect(issued).to_contain_text("机械密封圈")
    voucher = issued.locator("small").inner_text().split()[-1]
    check(len(voucher) >= 8 and voucher != number, "No voucher visible")
    print("VOUCHER", voucher, flush=True)
    beat("仓管员  ·  凭证查询", "再次查询原领料单，核对已生成的出库凭证，避免重复发料。")
    click("查凭证")
    expect(t.locator(".el-message-box")).to_contain_text(voucher)
    t.wait_for_timeout(3500)
    click("知道了")
    beat("仓管员  ·  预警", "机械密封圈剩余 2 件。余额达到下限，库存页面显示预警。", 7)
    nav("stock")
    expect(item).to_contain_text("2 件")
    expect(item).to_contain_text("库存预警")
    beat("仓管员  ·  流水核对", "对照原凭证查看出库流水。库存减少 1 件，原单位成本为 10 元。")
    click("出入库流水")
    record = t.locator(".entry").filter(has_text=voucher)
    expect(record).to_have_count(1)
    expect(record).to_contain_text("-1")
    record.scroll_into_view_if_needed()
    beat("现场跳时  ·  第一次完工", "模拟更换密封圈后，维修员提交处理记录，等待独立验收。", 9)
    target("tech")
    act("提交完工", "待验收", "已更换机械密封圈，完成现场清理。")
    beat("验收员  ·  退回返修", "验收员发现缺少试运行记录，在原工单写明原因并退回。", 10)
    target("qa")
    act("退回返修", "维修中", "缺少试运行结果，请复测轴封并补充记录。")
    beat("维修员  ·  查看反馈", "原工单回到维修中。打开退回意见，核对需要补充的证据。")
    target("tech")
    main.locator(".note").filter(has_text="缺少试运行").first.scroll_into_view_if_needed()
    beat("现场跳时  ·  再次完工", "模拟完成试运行。补充复测结论后，再次提交同一张工单。")
    act("提交完工", "待验收", "试运行后复查轴封，无渗漏，运行平稳。")
    beat("验收员  ·  再验收", "对照两次维修记录和退回原因，验收员确认复测结果。", 10)
    check(target("qa") == number, "Different order at final acceptance")
    act("验收通过", "已验收", "复核轴封无渗漏，验收通过。")
    beat("验收员  ·  时间线", "同一张工单保留退回、补充和最终验收记录，可以逐项追溯。")
    main.locator(".timeline li").filter(has_text="验收通过").first.scroll_into_view_if_needed()
    beat("维修员  ·  工时登记", "在仓储与核算中按工单号登记本次模拟作业的总工时 0.5 小时。", 9)
    role("tech")
    nav("materials")
    click("工时与成本")
    labor = t.locator(".materials article").filter(has_text=number)
    labor.locator("input").fill("0.5")
    t.wait_for_timeout(1200)
    labor.get_by_role("button", name="登记工时").click()
    expect(labor).to_contain_text("待核定")
    nav("")
    beat("运维主管  ·  工时核定", "获价格授权的主管审核工时，按每小时 60 元核定人工费。", 9)
    role("chief")
    nav("materials")
    click("工时与成本")
    labor.locator("input").fill("60")
    t.wait_for_timeout(2100)
    labor.get_by_role("button", name="核定工时与费率").click()
    expect(labor).to_contain_text("已汇总")
    expect(labor).to_contain_text("40.00")
    beat("运维主管  ·  成本归集", "材料 10 元、人工 30 元。工单验收与工时核定均完成，水泵累计维修费增加 40 元。", 10)
    labor.scroll_into_view_if_needed()
    t.wait_for_timeout(max(1, (due-time.monotonic())*1000))
    check(not errors, str(errors))


def run():
    parser = argparse.ArgumentParser()
    parser.add_argument("--base", default="http://127.0.0.1:18104")
    parser.add_argument("--output", type=Path, default=OUTPUT)
    options = parser.parse_args()
    base = options.base.rstrip("/")
    url = urlsplit(base)
    check(url.scheme == "http" and url.hostname in {"localhost", "127.0.0.1"} and not url.path, "Only local demo URLs")
    check(not options.output.exists(), "Choose a new output file to preserve the existing recording")
    directory = Path(tempfile.mkdtemp(prefix="opsbridge-capture-"))
    print(directory, flush=True)
    scenes = []
    with sync_playwright() as pw:
        browser = pw.chromium.launch()
        context = browser.new_context(viewport=SIZE, record_video_dir=directory, record_video_size=SIZE,
                                      timezone_id="Asia/Shanghai", locale="zh-CN", reduced_motion="reduce")
        session = context.request.get(base + "/api/v1/session").json()
        check(session.get("demo") is True, "Requires demo mode")
        start = time.monotonic()
        t = context.new_page()
        try:
            perform(t, base, start, scenes)
        except Exception:
            print(t.locator("body").inner_text()[-1300:], flush=True)
            t.screenshot(path=directory / "failure.png")
            raise
        finally:
            context.close()
            browser.close()
            (directory / "scenes.json").write_text(json.dumps(scenes, ensure_ascii=False),encoding="utf-8")
        raw = t.video.path()
    render(directory, raw, scenes, options.output)


if __name__ == "__main__":
    run()
