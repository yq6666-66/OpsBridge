"""RC6 设备档案回归。仅用于有演示数据的隔离测试库，会新建设备、附件和调区记录。"""
import argparse
import binascii
import hashlib
import json
import struct
import zlib
from datetime import datetime, timezone
from urllib.error import HTTPError
from urllib.request import build_opener, HTTPCookieProcessor, ProxyHandler, Request
from uuid import uuid4

from smoke import Client, NoRedirect, require, one


def png():
    def chunk(kind, raw):
        return struct.pack('>I', len(raw))+kind+raw+struct.pack('>I', binascii.crc32(kind+raw))
    return (b'\x89PNG\r\n\x1a\n'+chunk(b'IHDR', struct.pack('>IIBBBBB', 1, 1, 8, 2, 0, 0, 0))
            +chunk(b'IDAT', zlib.compress(b'\x00\xfa\xfc\xee'))+chunk(b'IEND', b''))


def image_request(client, path, image=None, expected=200):
    headers = {}
    raw = None
    if image is not None:
        boundary = uuid4().hex
        headers = {'Idempotency-Key': uuid4().hex, 'X-CSRF-TOKEN': client.csrf,
                   'Content-Type': 'multipart/form-data; boundary='+boundary}
        raw = (f'--{boundary}\r\nContent-Disposition: form-data; name="label"\r\n\r\nPlate\r\n'
               f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="plate.png"\r\n'
               'Content-Type: image/png\r\n\r\n').encode()+image+f'\r\n--{boundary}--\r\n'.encode()
    request = Request(client.origin+path, data=raw, headers=headers)
    opener = build_opener(ProxyHandler({}), NoRedirect(), HTTPCookieProcessor(client.jar))
    try:
        response = opener.open(request, timeout=20)
    except HTTPError as err:
        response = err
    with response:
        require(response.status == expected, f'图片操作预期 {expected}，实际 {response.status}')
        return response.read()


def run(port):
    origin = f'http://127.0.0.1:{port}/api/v1'
    chief, restricted, east, tech = (Client(origin, actor) for actor in ('chief','chief2','east','tech'))
    code = 'LIFE-'+uuid4().hex[:10]
    path = '/asset-life/'+code
    chief.call('/enterprise/assets', dict(action='采购登记', name='归属回归', model='RC6', area='A区', code=code))
    profile = dict(revision=0, serial='OPS-'+code, start='2020-01-15', warranty='2021-02-01', cost='1000.12', residual='100.01', months=36)
    key = uuid4().hex
    east.call(path, expect=(403,))
    tech.call(path, expect=(403,))
    restricted.call(path+'/profile', profile, expect=(403,))
    receipt = chief.call(path+'/profile', profile, key=key)
    require(receipt == chief.call(path+'/profile', profile, key=key), '档案重试结果不符')
    chief.call(path+'/profile', {**profile, 'cost':'1000.50'}, key=key, expect=(409,))
    chief.call(path+'/profile', profile, expect=(409,))
    actual = chief.call(path)
    require(actual['value']['remaining'] == 100.01 and len(actual['versions']) == 1, '净值或版本不符')
    masked = restricted.call(path)
    require(not masked['price'] and 'value' not in masked and 'cost' not in masked['profile'], '非授权价格泄漏')
    image_request(chief,path+'/images',b'not an image',409)
    image_request(chief,path+'/images',png())
    image_request(chief,path+'/images',png(),409)
    photo = one(chief.call(path)['images'],label='Plate')
    url = path+'/images/'+str(photo['id'])
    require(hashlib.sha256(image_request(chief,url)).hexdigest() == photo['digest'], '附件摘要错误')
    image_request(restricted,url,expected=403)
    move = {'revision':0,'from':'A区','to':'B区','reason':'隔离库设备迁移'}
    restricted.call(path+'/move', move, expect=(403,))
    key = uuid4().hex
    moved = chief.call(path+'/move', move, key=key)
    require(moved == chief.call(path+'/move', move, key=key), '重复调区未复用结果')
    restricted.call(path, expect=(403,))
    post = chief.call(path)
    require(post['asset']['area']=='B区' and len(post['moves'])==1,'调区历史不符')
    chief.call(path+'/move', {**move, 'from':'B区','to':'A区'}, expect=(409,))
    return dict(ok=True, code=code, checkedAt=datetime.now(timezone.utc).isoformat(), value=actual['value'],
                checks=['岗位与园区','折旧和价格字段隔离','旧版本与操作标识重放','附件校验和权限','区域迁移与历史'])


if __name__=='__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--port',type=int,required=True)
    parser.add_argument('--isolated',action='store_true',required=True)
    print(json.dumps(run(parser.parse_args().port),ensure_ascii=False,indent=2))
