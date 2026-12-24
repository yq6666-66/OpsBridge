"""局域演示服务报表校验，只读数据。"""
from datetime import datetime, timezone
from io import BytesIO
import argparse
import json
from urllib.parse import urlencode
from xml.etree import ElementTree as ET
from zipfile import ZipFile

from asset_life_smoke import image_request
from smoke import Client, require


def run(port):
    base = f'http://127.0.0.1:{port}/api/v1'
    chief, restricted, summary = [Client(base,u) for u in ('chief','chief2','summary')]
    def url(report):
        keys = ('from','to','area','snapshot')
        return '/reports/operations.xlsx?'+urlencode({k:report[k] for k in keys})

    def check(actor, with_price):
        report = actor.call('/reports/operations')
        require(('cost' in report)==with_price,'价格列授权不符')
        raw = image_request(actor,url(report))
        with ZipFile(BytesIO(raw)) as book:
            text = book.read('xl/worksheets/sheet3.xml').decode()
            xml = ET.fromstring(text)
            rows = xml.findall('.//{*}row')
            require(len(rows)==report['detailCount']+1,'导出行数与大屏不符')
            require(('材料（元）' in text)==with_price,'费用列可见性不符')
            require(all(o['no'] in text for o in report['details']),'可见明细未全部导出')
            require(report['snapshot'] in book.read('xl/worksheets/sheet1.xml').decode(),'导出快照不一致')
        actor.call(url({**report,'snapshot':'expired'}),expect=(409,))
        return report

    a = check(chief,True)
    b = check(restricted,False)
    require('details' not in summary.call('/reports/operations'),'汇总岗位可见明细')
    summary.call(url(a),expect=(403,))
    return dict(ok=True,checkedAt=datetime.now(timezone.utc).isoformat(),
                detailRows=a['detailCount'],restrictedRows=b['detailCount'],
                checks=['行数与编号一致','价格列隔离','汇总岗位拒绝导出','过期结果拒绝导出'])


if __name__=='__main__':
    p=argparse.ArgumentParser()
    p.add_argument('--port',type=int,required=True)
    print(json.dumps(run(p.parse_args().port),ensure_ascii=False,indent=2))
