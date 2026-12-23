"""T19. Writes six new points in an isolated demo, waits for real elapsed silence."""
import argparse
import json
import time
from datetime import datetime, timezone
from uuid import uuid4
from playwright.sync_api import sync_playwright, expect
from smoke import Client, one, require

parser = argparse.ArgumentParser()
parser.add_argument("--isolated", required=True, action="store_true")
parser.add_argument("--port", type=int, required=True)
args = parser.parse_args()
require(1 <= args.port <= 65535 and args.port != 18080, "请使用专用库")
base = f"http://127.0.0.1:{args.port}/"
chief = Client(base+"api/v1", "chief")
require(chief.call("/monitor")["mqtt"] == "未启用", "请先关闭其他采集程序")
cases = [
    ("P-01","流量","m³/h",40,70,38), ("T-02","水温","℃",22,26,27),
    ("A-03","溶解氧","mg/L",6,12,4), ("F-04","压差","kPa",0,40,45),
    ("L-05","水位","cm",100,160,90), ("E-06","电流","A",0,15,18)
]
prefix = "RT-"+uuid4().hex[:6].upper()
points = []
for idx,(device, metric, unit, low, high, outside) in enumerate(cases, 1):
    code = prefix+"-"+str(idx)
    chief.call("/monitor/points", dict(code=code,deviceCode=device,metric=metric,unit=unit,
               x=10*idx,y=65,limits=dict(low=low,high=high,cycles=3,revision=0)))
    normal = (low+high)/2
    points.append(dict(case=f"T19-0{idx}",code=code,device=device,metric=metric,unit=unit,
                       low=low,high=high,values=[normal]+[outside]*4+[normal]*3))


def send(indices):
    for p in points:
        for i in indices:
            stamp = datetime.fromtimestamp((start+i*60000)/1000,timezone.utc).isoformat(timespec="milliseconds")
            reply = chief.call("/monitor/"+p["code"]+"/samples",dict(messageId=f"tick-{i}",sampledAt=stamp,
                              metric=p["metric"],unit=p["unit"],value=p["values"][i]))
            require(reply["result"] == "已采纳","样本未生效")


def compare(state):
    for page in (screen, detail):
        page.reload(wait_until="networkidle")
    snap = chief.call("/monitor")
    rows = []
    for p in points:
        code = p["code"]
        point = one(snap["points"],code=code)
        alarm = one(snap["alarms"],code=code)
        active = state == "告警"
        require(point["state"] == state and alarm["revision"] == 1 and
                alarm["openedAt"] == start+180000 and alarm["peak"] == p["values"][1] and
                alarm["restoredAt"] == (None if active else start+420000) and
                point["activeId"] == (alarm["id"] if active else None),"告警时序或状态不符")
        row = screen.locator(".signals .row").filter(has_text=code)
        expect(row).to_contain_text(state)
        detail.locator("button.point").filter(has_text=code).click()
        section = detail.locator(".detail")
        expect(section.locator("h2").first).to_contain_text(code)
        expect(section.locator("h2").first).to_contain_text(state)
        value = f'{p["values"][-1]:g} {p["unit"]}'
        expect(section.locator(".measure b")).to_have_text(value)
        expect(row).to_contain_text(value)
        expect(section).to_contain_text(f'正常范围 {p["low"]} 至 {p["high"]} {p["unit"]}')
        rows.append(dict(code=code,screen=row.inner_text(),detail=section.locator("h2").first.inner_text(),
                         reading=value,alarm=alarm["id"],restored=alarm["restoredAt"]))
    return dict(state=state,serverMs=snap["now"],rows=rows)


with sync_playwright() as pw:
    browser = pw.chromium.launch()
    screen = browser.new_page(viewport={"width":1920,"height":1080})
    detail = browser.new_page(viewport={"width":360,"height":800})
    screen.goto(base+"#/screen", wait_until="networkidle")
    detail.goto(base, wait_until="networkidle")
    detail.locator(".account").click()
    detail.locator(".switcher button").filter(has=detail.get_by_text("patrol",exact=True)).click()
    expect(detail.locator(".account")).to_contain_text("巡检员")
    detail.goto(base+"#/monitor", wait_until="networkidle")
    start = chief.call("/monitor")["now"]-420000
    send(range(7))
    checks = [compare("告警")]
    send([7])
    stopped = time.monotonic()
    checks.append(compare("正常"))
    time.sleep(max(0,121-(time.monotonic()-stopped)))
    waited = time.monotonic()-stopped
    checks.append(compare("断报"))
    browser.close()
print(json.dumps(dict(method="历史序列，恢复后实等。Chromium 主管 1920×1080，巡检员 360×800",
      start=start,stoppedSeconds=round(waited,2),points=points,checks=checks),ensure_ascii=False,indent=2))
