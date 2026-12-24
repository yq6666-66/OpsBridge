"""Check joint alert replay and human review on an isolated new demo instance."""
import argparse
import json
from smoke import Client,one,require


def run(port):
    url=f'http://127.0.0.1:{port}/api/v1'
    chief,east,patrol=[Client(url,u) for u in ['chief','east','patrol']]
    path='/alarm-pairs/Q-01'
    cfg=dict(companion='T-01',revision=0,enabled=True)
    east.call(path,expect=(403,))
    patrol.call(path,cfg,expect=(403,))
    chief.call(path,dict(cfg,companion='D-01'),expect=(409,))
    chief.call(path,cfg)
    chief.call(path,cfg,expect=(409,))
    before=len(chief.rows('orders'))
    chief.call('/monitor/Q-01/demo',{})
    chief.call(path+'/evaluate',{})
    require(len(chief.rows('orders'))==before,'单信号误立单')
    chief.call('/monitor/T-01/demo',{})
    for _ in range(2):
        chief.call(path+'/evaluate',{})
    alarm=one(chief.call('/monitor')['alarms'],code='Q-01')
    require(alarm['orderNo'] and not alarm['ackAt'] and len(chief.rows('orders'))==before+1,'联合规则未唯一立单')
    ticket=one(chief.rows('orders'),no=alarm['orderNo'])
    require(ticket['status']=='待审核' and ticket['deviceCode']=='P-01','联合工单未进入人工审核')
    record=f"/monitor/alarms/{alarm['id']}"
    chief.call(record,dict(action='ack'))
    chief.call(record,dict(action='report',note='不另建',deviceCode='P-01'),expect=(409,))
    chief.call(record,dict(action='check',note='已确认现场，保留规则关联'))
    updated=one(chief.call('/monitor')['alarms'],code='Q-01')
    require(updated['orderNo']==alarm['orderNo'] and updated['ackAt'],'人工核查丢失关联')
    chief.call(path,dict(cfg,revision=1,enabled=False))
    chief.call(path+'/evaluate',{},expect=(409,))
    return dict(order=ticket['no'],status=ticket['status'],before=before,after=len(chief.rows('orders')),
                linkedAfterReview=updated['orderNo'],ruleDisabled=True)


if __name__=='__main__':
    parser=argparse.ArgumentParser()
    parser.add_argument('--isolated',action='store_true',required=True)
    parser.add_argument('--port',type=int,required=True)
    args=parser.parse_args()
    require(args.port>18081,'需要专用演示库')
    print(json.dumps(run(args.port),ensure_ascii=False,indent=2))
