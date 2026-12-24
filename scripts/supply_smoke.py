"""End-to-end inventory checks. Only on a new, disposable demo database."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from uuid import uuid4
import json

from smoke import Client, one, require


def run(port, mode):
    origin = f"http://127.0.0.1:{port}/api/v1"
    store, chief, second, east, tech = [Client(origin, n) for n in ('store','chief','chief2','eaststore','tech')]
    results = {}
    part = 'SP-002'
    if mode == 'restore':
        t = one(chief.call('/supply')['transfers'], status='差异待查',partCode=part)
        balance = one(east.call('/materials')['balances'], warehouse='WH03',partCode=part)
        require(t['received']==8 and t['amount']==130 and t['receivedAmount']==104 and balance['qty']==8,'恢复账实不符')
        repeat = east.call(f"/supply/transits/{t['id']}",dict(action='签收',qty=8,note='缺少两件',version=3),key='retry-eight')
        require(len(east.call(f"/supply/transits/{t['id']}"))==4,'恢复重放重复入账')
        return dict(received=t['received'],frozen=t['qty']-t['received'],onHand=balance['qty'],amount=t['receivedAmount'],
                    inTransit=t['amount']-t['receivedAmount'],replayed=repeat['result'])

    # Use a fresh empty bin in the auxiliary warehouse to preserve the seed main stock.
    store.call('/suppliers',dict(name='演练轴承厂',partCode=part,quote=15,leadDays=3,enabled=True))
    vendor=one(store.call('/supply')['suppliers'],name='演练轴承厂')
    def create(url,body):
        return int(store.call(url,body)['result'].split(' · ')[0].split('-')[1])
    base='/supply/purchases'
    pid=create(base,dict(warehouse='WH02',bin='A02',supplierId=vendor['id'],price=13,qty=10))
    path=f'{base}/{pid}'
    store.call(path,dict(action='批准',version=1),expect=(403,))
    chief.call(path,dict(action='批准',version=1))
    store.call(path,dict(action='收货',version=2,qty=4))
    store.call(path,dict(action='收货',version=3,qty=7),expect=(409,))
    store.call(path,dict(action='收货',version=3,qty=6))
    balance=one(store.call('/materials')['balances'],warehouse='WH02',partCode=part)
    require(balance['qty']==10 and balance['amount']==130,'采购对账失败')
    results['purchase']=[balance['qty'],balance['amount']]
    base='/supply/transits'
    body=dict(source='WH02',target='WH03',partCode=part,fromBin='A02',toBin='B01',qty=10)
    store.call('/transfers',dict(body,fromWarehouse='WH02',toWarehouse='WH03'),expect=(403,409))
    tid=create(base,body)
    path=f'{base}/{tid}'
    second.call(path,dict(action='批准',version=1),expect=(403,))
    store.call(path,dict(action='发货',version=1),expect=(409,))
    chief.call(path,dict(action='批准',version=1))
    def dispatch(i):
        client=Client(origin,'store')
        return client.call(path,dict(action='发货',version=2),key='ship-'+str(tid))
    with ThreadPoolExecutor(2) as pool:
        a,b=pool.map(dispatch,range(2))
    require(a==b,'并发发货结果不唯一')
    store.call(path,dict(action='发货',version=2),expect=(409,))
    store.call(path,dict(action='签收',version=3,qty=8),expect=(403,))
    east.call(path,dict(action='签收',version=3,qty=11),expect=(409,))
    require(not any(b['qty'] for b in east.call('/materials')['balances'] if b['partCode']==part),'未签收入账')
    data=dict(action='签收',qty=8,note='缺少两件',version=3)
    receipt=east.call(path,data,key='retry-eight')
    require(east.call(path,data,key='retry-eight')==receipt,'回执不一致')
    east.call(path,dict(data,qty=9),key='retry-eight',expect=(409,))
    r=one(chief.call('/supply')['transfers'],id=tid)
    require(r['status']=='差异待查' and r['receivedAmount']==104 and r['received']==8 and r['amount']==130,'冻结差异不符')
    require('amount' not in one(east.call('/supply')['transfers'],id=tid),'价格泄漏')
    require(len(east.call(path))==4,'重复登记')
    results.update(received=r['received'],frozen=r['qty']-r['received'],onHand=r['receivedAmount'],inTransit=r['amount']-r['receivedAmount'],
                   concurrentDispatch=a==b,events=len(east.call(path)))
    if mode=='snapshot':
        return results

    patrol, manager, worker=[Client(origin,n) for n in ('eastpatrol','east','easttech')]
    no=patrol.call('/work-orders',dict(deviceCode='EAST-01',description='东园轴承更换',category='机械故障'))['result']
    for who,action in [(manager,'审核通过'),(manager,'派单'),(worker,'接单'),(worker,'开始维修')]:
        order=one(manager.rows('orders'),no=no)
        who.call(f"/work-orders/{order['id']}/actions",dict(action=action,assignee='easttech',note=action,version=order['version'],round=order['reviewRound']))
    line=dict(orderId=order['id'],warehouse='WH03',partCode=part,bin='B01',qty=1)
    worker.call('/pickings',dict(line,warehouse='WH02'),expect=(403,))
    pick=worker.call('/pickings',line)['result']
    act=f'/pickings/{pick}/actions'
    manager.call(act,dict(action='批准'))
    store.call(act,dict(action='出库'),expect=(403,))
    east.call(act,dict(action='出库'))
    require(one(east.call('/materials')['balances'],partCode=part)['qty']==7,'实收未能领用')
    issue=one(worker.call('/materials')['issues'],partCode=part,no=no)
    ret=worker.call('/material-returns',dict(issueLineId=issue['id'],qty=1))['result'].split('-')[1]
    east.call('/material-returns/'+ret+'/receive',{})
    east.call(path,dict(action='补收',version=4,qty=3),expect=(409,))
    east.call(path,dict(action='补收',version=4,qty=2))
    require(one(chief.call('/supply')['transfers'],id=tid)['status']=='已签收','补收未关闭')
    require(one(east.call('/materials')['balances'],partCode=part)['qty']==10,'退料未回原仓')
    results.update(issued=1,returned=1,final=10)
    return results


if __name__=='__main__':
    parser=argparse.ArgumentParser()
    parser.add_argument('--isolated',action='store_true',required=True)
    parser.add_argument('--port',type=int,required=True)
    parser.add_argument('--mode',choices=['snapshot','restore','full'],default='full')
    args=parser.parse_args()
    require(args.port not in (18080,18081),'拒绝共享演示库')
    print(json.dumps(run(args.port,args.mode),ensure_ascii=False,indent=2))
