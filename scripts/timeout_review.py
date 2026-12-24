"""Delay real commits in an isolated browser and verify read-back without resubmitting."""
import argparse
import asyncio
import json
import time
from uuid import uuid4
from playwright.async_api import async_playwright,expect
from smoke import Client,one,require

async def run(port):
    base=f'http://127.0.0.1:{port}/'
    api=base+'api/v1'
    chief,tech,store,patrol,admin=[Client(api,u) for u in ('chief','tech','store','patrol','admin')]
    order=one(tech.rows('orders'),no='WO-DEMO-002',status='维修中')
    part='SP-003'
    def stock():
        return one(store.rows('stock'),partCode=part,bin='A01',warehouse='WH01')['qty']
    start=stock()
    require(start>=1,'缺少 SP-003 样本')
    pid=tech.call('/pickings',dict(orderId=order['id'],warehouse='WH01',partCode=part,bin='A01',qty=1))['result']
    chief.call(f'/pickings/{pid}/actions',dict(action='批准'))
    result={'scope':'Chromium 真实写库，延迟响应超过 20 秒，模拟网络故障'}
    async with async_playwright() as pw:
        browser=await pw.chromium.launch()
        async def role(user,page):
            await page.goto(base,wait_until='networkidle')
            await page.locator('.account').click()
            await page.locator('.switcher button').filter(has=page.get_by_text(user,exact=True)).click()
            await page.wait_for_load_state('networkidle')
        async def delay(route):
            response=await route.fetch()
            require(response.ok,'真实写入失败')
            await asyncio.sleep(22)
            try:
                await route.fulfill(response=response)
            except Exception:
                # The application timeout may have already closed this request.
                pass
        async def issue():
            p=await browser.new_page()
            await role('store',p)
            await p.goto(base+'#/picks/'+pid)
            url=api+f'/pickings/{pid}'
            calls=[]
            async def write(route):
                calls.append(route.request.headers['idempotency-key'])
                await delay(route)
            await p.route(url+'/actions',write)
            await p.route(url+'/issue-result',lambda r:r.abort(),times=1)
            btn=p.get_by_role('button',name='确认出库',exact=True).first
            await btn.click()
            submit=p.locator('dialog[open] button[type=submit]')
            begin=time.monotonic()
            await submit.click()
            box=p.locator('.el-message-box')
            await expect(box).to_contain_text('暂时无法查回凭证',timeout=32000)
            elapsed=time.monotonic()-begin
            await box.get_by_role('button',name='关闭',exact=True).last.click()
            await btn.click()
            await submit.click()
            d=p.locator('dialog[open]')
            await expect(d).to_contain_text('上次结果尚待核实')
            await p.keyboard.press('Escape')
            await p.get_by_role('button',name='查凭证',exact=True).first.click()
            voucher=one(store.rows('pickings'),id=int(pid))['issueNo']
            await expect(box).to_contain_text(voucher)
            require(len(calls)==1 and stock()==start-1 and elapsed>=19,'超时保护未生效')
            result['T06-02']=dict(elapsed=round(elapsed,2),posts=len(calls),stockBefore=start,stockAfter=stock(),
                                  receiptPrefix=voucher[:9],blockedRepeat=True,readBack=True)
        async def upload():
            p=await browser.new_page()
            await role('admin',p)
            code='WEAK-'+uuid4().hex[:8]
            await p.get_by_role('link',name='实施中心').click()
            await p.get_by_role('button',name='字段映射').click()
            await p.get_by_label('目标模板').select_option('PART')
            await p.get_by_label('来源数据').fill('类别\t物料号\t备件名称\t单位\t规格\n耗材\t'+code+'\t弱网样本\t件\tA')
            await p.locator('.mapping select').first.select_option(label='物料号')
            await p.get_by_role('button',name='生成预检批次').click()
            async with p.expect_response('**/api/v1/implementation/mapping') as req:
                await p.get_by_role('button',name='开始预检').click()
            batch=(await (await req.value).json())['batchId']
            await p.get_by_role('link',name='前往最近批次确认导入').click()
            row=p.locator('.entry').filter(has_text=batch)
            await row.click()
            await p.route(api+'/imports/'+batch+'/commit',delay)
            await p.get_by_role('button',name='确认导入').click()
            begin=time.monotonic()
            await p.get_by_role('dialog').get_by_role('button',name='确认导入').click()
            await expect(p.locator('main')).to_contain_text('未收到办理结果',timeout=32000)
            elapsed=time.monotonic()-begin
            await row.click()
            await expect(p.locator('main')).to_contain_text('已入账')
            record=admin.call('/imports/'+batch)
            require(len(record['voucherNos'])==1 and record['status']=='COMMITTED' and elapsed>=19,'批次状态不符')
            result['T07-04']=dict(elapsed=round(elapsed,2),batchPrefix=batch[:10],receiptCount=len(record['voucherNos']),state=record['status'])
        async def wrong():
            p=await browser.new_page()
            await role('patrol',p)
            await p.goto(base+'#/tasks')
            row=p.locator('.entry').filter(has_text='P-01').filter(has_text='执行巡检').first
            await row.get_by_role('button',name='执行巡检').click()
            d=p.locator('dialog[open]')
            await d.get_by_placeholder('扫码或手动输入设备编码').fill('P-02')
            await d.locator('textarea').fill('同区错误设备')
            await d.locator('button[type=submit]').click()
            await expect(d).to_contain_text('设备编码与巡检任务不符')
            require(any(t['status']=='待巡检' and t['deviceCode']=='P-01' for t in patrol.rows('tasks')),'错误巡检改变任务')
            result['T04-02']=dict(task='P-01',input='P-02',unchanged=True)
        outcomes=await asyncio.gather(issue(),upload(),wrong(),return_exceptions=True)
        await browser.close()
        for e in outcomes:
            if isinstance(e,BaseException):raise e
    return result

if __name__=='__main__':
    parser=argparse.ArgumentParser()
    parser.add_argument('--isolated',action='store_true',required=True)
    parser.add_argument('--port',type=int,required=True)
    args=parser.parse_args()
    require(args.port>18081 and args.port!=18120,'仅限专用测试端口')
    print(json.dumps(asyncio.run(run(args.port)),ensure_ascii=False,indent=2))
