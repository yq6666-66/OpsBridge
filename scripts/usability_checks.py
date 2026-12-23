"""Isolated desktop and mobile Chromium checks, without using a real camera or human participants."""
from playwright.sync_api import sync_playwright,expect
import argparse,json
from pathlib import Path

p=argparse.ArgumentParser()
p.add_argument("--port",type=int,required=True)
p.add_argument("--isolated",action="store_true",required=True)
p.add_argument("--out",type=Path,required=True)
args=p.parse_args()
base=f"http://127.0.0.1:{args.port}/"
args.out.mkdir(exist_ok=True,parents=True)
data={}
with sync_playwright() as pw:
    b=pw.chromium.launch()
    page=b.new_page(viewport={"width":640,"height":480},device_scale_factor=2)
    page.set_default_timeout(12000)
    assert page.request.get(base+"api/v1/session").json()["demo"]
    page.goto(base,wait_until="networkidle")
    def role(name):
        page.locator(".account").click()
        page.locator(".switcher button").filter(has=page.get_by_text(name,exact=True)).click()
        page.wait_for_load_state("networkidle")
        expect(page.locator(".account")).to_be_visible()
    role("admin")
    page.goto(base+"#/imports")
    page.get_by_label("选择工作簿").set_input_files("docs/templates/DEVICE-sample.xlsx")
    page.get_by_role("button",name="预检文件").click()
    wrap=page.locator(".tableWrap")
    expect(wrap).to_be_visible()
    for text in ("原值","错误原因","修正建议"):
        expect(wrap).to_contain_text(text)
    data["errorReport"]=wrap.evaluate("""e=>{e.scrollLeft=e.scrollWidth;return {width:e.clientWidth,content:e.scrollWidth,scrolled:e.scrollLeft,pageOverflow:document.documentElement.scrollWidth-innerWidth}}""")
    assert data["errorReport"]["scrolled"]>0 and data["errorReport"]["pageOverflow"]<=1
    wrap.screenshot(path=args.out/"correction.png")
    role("patrol")
    page.set_viewport_size(dict(width=360,height=800))
    page.goto(base+"#/tasks")
    page.get_by_role("link",name="P-01 场馆定位").first.click()
    expect(page.locator(".pin.chosen")).to_contain_text("Q-01")
    expect(page.locator("main")).to_contain_text("P-01")
    page.goto(base+"#/devices/P-02")
    page.get_by_role("link",name="场馆定位").click()
    expect(page.locator("main")).to_contain_text("未定位")
    expect(page.locator(".pin.chosen")).to_have_count(0)
    page.get_by_text("返回设备台账").click()
    expect(page.locator("main")).to_contain_text("P-02")
    data["unlocated"]=True
    page.goto(base+"#/tasks")
    page.get_by_role("button",name="执行巡检").first.click()
    expect(page.locator("dialog button[type=submit]")).to_be_visible()
    dialog=page.locator("dialog[open]")
    fields=dialog.locator("input,button,textarea,select")
    data["touch"]=fields.evaluate_all("""els=>els.filter(e=>e.clientWidth).map(e=>({control:e.getAttribute('aria-label')||e.textContent.slice(0,12)||e.tagName,width:e.offsetWidth,height:e.offsetHeight}))""")
    assert all(min(item['width'],item['height'])>=44 for item in data["touch"])
    page.get_by_placeholder("扫码或手动输入设备编码").fill("EAST-01")
    dialog.locator("textarea").fill("越区演练")
    dialog.locator("button[type=submit]").click()
    expect(dialog.get_by_role("alert")).to_contain_text("不符")
    page.once("dialog",lambda d:d.accept())
    dialog.get_by_role("button",name="取消").click()
    page.goto(base+"#/devices/EAST-01")
    expect(page.locator("main")).to_contain_text("无权访问")
    expect(page.locator("main")).not_to_contain_text("东园区循环泵")
    data["maskedDetail"]=True
    page.set_viewport_size(dict(width=1280,height=800))
    page.goto(base+"#/home",wait_until="networkidle")
    data["colors"]=page.evaluate("""()=>{const style=getComputedStyle(document.body);const btn=getComputedStyle(document.querySelector('.heading .primary'));return {body:style.color,background:getComputedStyle(document.documentElement).backgroundColor,action:btn.color,button:btn.backgroundColor}}""")
    b.close()
import re
def lum(c):
    rgb=[int(x)/255 for x in re.findall('[0-9]+',c)[:3]]
    return sum(w*(x/12.92 if x<=0.04045 else ((x+.055)/1.055)**2.4) for x,w in zip(rgb,[.2126,.7152,.0722]))
def ratio(a,b):
    x,y=sorted((lum(a),lum(b)))
    return round((y+.05)/(x+.05),2)
d=data['colors']
data['contrast']=dict(body=ratio(d['body'],d['background']),primary=ratio(d['action'],d['button']),
                      focusAgainstWhite=ratio('57 126 220','255 255 255'))
print(json.dumps(data,ensure_ascii=False,indent=2))
