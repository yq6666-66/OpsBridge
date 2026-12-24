"""T07-02/04. Real Excel preview, timeout and replay on an isolated demo instance."""
import argparse
import hashlib
import io
import json
import time
import zipfile
from pathlib import Path
from uuid import uuid4
from xml.etree import ElementTree as ET
from playwright.sync_api import sync_playwright, expect
from smoke import Client, require
from import_smoke import workbook


def sheet(kind, rows):
    path = Path(__file__).resolve().parents[1]/'docs'/'templates'/f'{kind}-template.xlsx'
    buf = io.BytesIO()
    with zipfile.ZipFile(path) as src, zipfile.ZipFile(buf, 'w') as out:
        for name in src.namelist():
            data = src.read(name)
            if name == 'xl/worksheets/sheet1.xml':
                ns = '{http://schemas.openxmlformats.org/spreadsheetml/2006/main}'
                root = ET.fromstring(data)
                root.find(ns+'dimension').set('ref', 'A1:'+chr(64+len(rows[0]))+str(len(rows)+1))
                for i, values in enumerate(rows, 2):
                    row = ET.SubElement(root.find(ns+'sheetData'), ns+'row', r=str(i))
                    for c, value in enumerate(values):
                        cell = ET.SubElement(row, ns+'c', r=chr(65+c)+str(i), t='inlineStr')
                        ET.SubElement(ET.SubElement(cell, ns+'is'), ns+'t').text = value
                data = ET.tostring(root, encoding='utf-8')
            out.writestr(name, data)
    return buf.getvalue()


def run(port, folder):
    base = f'http://127.0.0.1:{port}/'
    api = base+'api/v1'
    admin, store = (Client(api, u) for u in ['admin', 'store'])
    tag = 'T07-'+uuid4().hex[:6].upper()
    codes = [tag+str(i) for i in range(1, 7)]
    rows = [['WH01','A01',c,'3','10.00','2','2026-12-23'] for c in codes]
    bad = [r[:] for r in rows]
    bad[1][3], bad[4][1] = '-1', 'A-09'
    folder.mkdir(parents=True, exist_ok=False)
    with sync_playwright() as pw:
        browser = pw.chromium.launch()
        p = browser.new_page()
        p.goto(base, wait_until='networkidle')
        p.locator('.account').click()
        p.locator('.switcher button').filter(has=p.get_by_text('admin', exact=True)).click()
        p.wait_for_load_state('networkidle')
        p.goto(base+'#/imports')

        def preview(kind, data, name):
            binary = sheet(kind, data)
            file = folder/(name+'.xlsx')
            file.write_bytes(binary)
            p.get_by_label('模板类型').select_option(kind)
            p.get_by_label('选择工作簿').set_input_files(file)
            with p.expect_response(api+'/imports/preview') as response:
                p.get_by_role('button', name='预检文件').click()
            require(response.value.ok, '预检失败')
            return response.value.json()

        def commit():
            p.get_by_role('button', name='确认导入').click()
            p.get_by_role('dialog').get_by_role('button', name='确认导入').click()

        def download(batch, suffix, count):
            response = p.request.get(api+'/imports/'+batch+'/'+suffix)
            require(response.ok and workbook(response.body()) == count+1, '下载工作簿行数不符')
            (folder/(suffix+'.xlsx')).write_bytes(response.body())

        parts = preview('PART', [[c,'密封圈','密封件','DN50','件'] for c in codes], 'parts')
        with p.expect_response(api+'/imports/'+parts['batchId']+'/commit') as saved:
            commit()
        require(saved.value.json()['status']=='COMMITTED', '备件未入账')
        first = preview('OPENING', bad, 'invalid')
        require(first['rowCount']==6 and [e['rowNo'] for e in first['errors']]==[3,6], '未定位两处错误')
        download(first['batchId'], 'errors', 2)
        require(not any(r['partCode'] in codes for r in store.rows('ledger')), '错误批次仍产生流水')
        next_batch = preview('OPENING', rows, 'corrected')
        require(next_batch['status']=='READY' and admin.call('/imports/'+first['batchId'])['status']=='SUPERSEDED', '批次状态错误')
        batch = next_batch['batchId']
        url = api+'/imports/'+batch+'/commit'
        observed = []

        def lose_response(route):
            request = route.request
            response = route.fetch()
            require(response.ok, '期初未提交')
            observed.append((request.headers['idempotency-key'], request.post_data_json, response.json()))
            # Withhold the successful response until the application aborts the request.
            time.sleep(21)
            try:
                route.abort()
            except Exception:
                pass

        p.route(url, lose_response)
        begin = time.monotonic()
        commit()
        expect(p.locator('main')).to_contain_text('未收到办理结果',timeout=32000)
        elapsed = time.monotonic()-begin
        p.locator('.entry').filter(has_text=batch).click()
        expect(p.locator('main')).to_contain_text('已入账')
        require(len(observed)==1 and elapsed>=19,'超时不符')
        key, payload, original = observed[0]
        receipt = admin.call('/imports/'+batch)
        retry = admin.call('/imports/'+batch+'/commit',payload,key=key)
        require(original==receipt==retry and len(retry['voucherNos'])==1,'原凭证不一致')
        voucher = retry['voucherNos'][0]
        download(batch, 'export', 6)
        browser.close()
    ledger = [r for r in store.rows('ledger') if r['partCode'] in codes]
    bins = [r for r in store.rows('stock') if r['partCode'] in codes]
    require(len(ledger)==len(bins)==6 and sorted(r['partCode'] for r in ledger)==codes
            and sorted(r['partCode'] for r in bins)==codes
            and all(r['warehouse']=='WH01' and r['bin']=='A01' for r in ledger+bins)
            and all(r['voucher']==voucher and r['delta']==3 and r['price']==10 for r in ledger)
            and all(r['qty']==3 for r in bins), '库位与流水不一致')
    return dict(scope='隔离库 Chromium，拦截真实提交响应并按原标识重试', batch=batch,
                errorRows=[3,6],invalidLedger=0,oldStatus='SUPERSEDED',elapsed=round(elapsed,2),
                requestSha256=hashlib.sha256(key.encode()).hexdigest(),payload=payload,
                browserPosts=1, replay=1, identical=True, voucher=voucher, ledger=ledger,
                bins=bins, total=18, amount=180, exportRows=6)


if __name__=='__main__':
    parser=argparse.ArgumentParser()
    parser.add_argument('--isolated',action='store_true',required=True)
    parser.add_argument('--port',type=int,required=True)
    parser.add_argument('--output',type=Path,required=True)
    args=parser.parse_args()
    require(args.port>18081 and args.port!=18120,'仅限专用测试端口')
    result=run(args.port,args.output)
    (args.output/'result.json').write_text(json.dumps(result,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
    print('T07-02/04 OK', result['elapsed'], result['total'])
