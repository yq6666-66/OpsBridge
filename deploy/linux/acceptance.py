"""Synthetic acceptance for explicitly named, isolated Linux Compose test projects only."""
import argparse
import datetime
import secrets
import json
from pathlib import Path
from uuid import uuid4
import requests
from ops import read, dump, check


class Client:
    def __init__(self, root, user, password, state):
        self.session=requests.Session()
        self.session.trust_env=False
        self.session.verify=str(state/"tls"/"server.crt")
        self.root=root
        data=self.call("session")
        check(not data["demo"], "Demo mode not allowed")
        self.session.headers.update({"X-CSRF-TOKEN":data["csrf"]})
        self.call("login",data={"username":user,"password":password})
        data=self.call("session")
        self.session.headers.update({"X-CSRF-TOKEN":data["csrf"]})
        self.change=data["user"]["mustChange"]

    def call(self, path, *, key=None, **kw):
        response=self.session.request("POST" if kw else "GET", self.root+"/"+path,
                                      headers={"Idempotency-Key":key or str(uuid4())},timeout=20,**kw)
        response.raise_for_status()
        if not response.content:
            return None
        if "application/json" in response.headers.get("Content-Type",""):
            return response.json()
        return response.content

    def ws(self):
        return self.call("workspace")


def multi_warehouse(users, create):
    """Post ten units in the auxiliary warehouse, receive eight in the east and replay the same request."""
    from hashlib import sha256
    from base64 import b64decode
    chief,store,east=[users[n] for n in ("chief","store","eaststore")]
    code="SP-IMP01"
    def create_id(path,body):
        return int(store.call(path,json=body)["result"].split(" · ")[0].split("-")[1])
    if create:
        # A generated 1 px PNG fixture. Only the sanitized attachment is expected in the backup.
        png=b64decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=")
        chief.call("asset-life/P-IMP01/images",data={"label":"Synthetic plate"},files={"file":("plate.png",png,"image/png")})
        store.call("suppliers",json=dict(name="Fixture",partCode=code,quote=13,leadDays=3,enabled=True))
        vendor,=store.call("supply")["suppliers"]
        pid=create_id("supply/purchases",dict(warehouse="WH02",bin="A02",supplierId=vendor["id"],qty=10,price=13))
        chief.call(f"supply/purchases/{pid}",json=dict(action="批准",version=1))
        store.call(f"supply/purchases/{pid}",json=dict(action="收货",qty=10,version=2))
        tid=create_id("supply/transits",dict(source="WH02",target="WH03",partCode=code,fromBin="A02",toBin="B01",qty=10))
        chief.call(f"supply/transits/{tid}",json=dict(action="批准",version=1))
        store.call(f"supply/transits/{tid}",json=dict(action="发货",version=2))
    photo,=chief.call("asset-life/P-IMP01")["images"]
    check(sha256(chief.call("asset-life/P-IMP01/images/"+str(photo["id"]))).hexdigest()==photo["digest"],
          "Asset checksum mismatch")
    transfer,=chief.call("supply")["transfers"]
    path="supply/transits/"+str(transfer["id"])
    if not create:
        check(transfer["status"]=="差异待查" and transfer["received"]==8,"Missing restored discrepancy")
    def receive():
        return east.call(path,key="acceptance-short-receipt",json=dict(action="签收",version=3,qty=8,note="缺少两件"))
    check(receive()==receive(),"Receipt replay mismatch")
    result,=chief.call("supply")["transfers"]
    check(result["status"]=="差异待查" and result["qty"]==10 and result["received"]==8
          and result["amount"]==130 and result["receivedAmount"]==104 and len(chief.call(path))==4,
          "Unexpected transit quantity, amount or history")
    balance,=east.call("materials")["balances"]
    check(balance["warehouse"]=="WH03" and balance["qty"]==8 and balance["amount"]==104,"East stock mismatch")
    return {"asset_digest_checked":True,"received":8,"received_amount":104,
            "frozen_in_transit":2,"transit_amount":26,"transfer_events":4}


def main():
    p=argparse.ArgumentParser()
    p.add_argument("state",type=Path)
    p.add_argument("--new-isolated-run",action="store_true")
    p.add_argument("--v3",action="store_true",help="Exercise three warehouses and a frozen short receipt")
    a=p.parse_args()
    cfg=read(a.state/"config.json")
    projects={"opsbridge_delivery_test","opsbridge_delivery_test_upgrade",
              "opsbridge_delivery_test_final","opsbridge_delivery_test_rc2",
              "opsbridge_delivery_test_rc2_upgrade","opsbridge_delivery_test_rc3",
              "opsbridge_delivery_test_rc4"}
    if a.v3:
        projects={"opsbridge_delivery_test_"+series+suffix
                  for series in ("v3","v3b","v3b_lab") for suffix in ("","_online","_replay")}
        check(cfg.get("OB_JOBS")=="false","V3 fixture requires --isolated")
    check(cfg["OB_PROJECT"] in projects and cfg["OB_LISTEN"]=="127.0.0.1",
          "Dedicated loopback test project required")
    root="https://127.0.0.1:"+cfg["OB_PORT"]+"/api/v1"
    accounts=["admin","chief","tech","store","patrol","qa1"]
    if a.v3:
        accounts.append("eaststore")
    f=a.state/"test-credentials.json"
    if a.new_isolated_run:
        import os
        os.umask(0o077)
        dump(f,{user:secrets.token_hex(20) for user in accounts})
    passwords=read(f)
    users={}
    for name in accounts:
        initial=cfg["OB_BOOTSTRAP"] if name=="admin" else secrets.token_hex(20)
        if a.new_isolated_run:
            if name!="admin":
                role={"qa1":"QA","eaststore":"STORE"}.get(name,name.upper())
                users["admin"].call("users",json=dict(username=name,name="Test "+name,role=role,
                                                        department="Test",password=initial))
                if a.v3 and name in {"chief","store","eaststore"}:
                    east=name=="eaststore"
                    users["admin"].call("enterprise/scope",json=dict(username=name,site="EAST" if east else "MAIN",
                              area="*",warehouse="WH03" if east else "*",price=True,multi=name=="chief"))
            session=Client(root,name,initial,a.state)
            check(session.change,"Set up a fresh delivery test project")
            session.call("password",json={"current":initial,"replacement":passwords[name]})
        users[name]=Client(root,name,passwords[name],a.state)
        check(not users[name].change,"Unexpected password prompt")
    admin,chief,tech,store,patrol,qa=[users[x] for x in accounts[:6]]
    if a.new_isolated_run:
        for kind in ("DEVICE","PART","OPENING"):
            binary=admin.call("imports/templates/"+kind+"?sample=true")
            batch=admin.call("imports/preview",data=dict(templateType=kind,templateVersion="1"),
                             files={"file":("sample.xlsx",binary)})
            check(batch["status"]=="READY","Preview failed")
            result=admin.call("imports/"+batch["batchId"]+"/commit",json={"version":batch["version"]})
            check(result["status"]=="COMMITTED","Commit failed")
        chief.call("inspection-tasks",json=dict(deviceCode="P-IMP01",assignee="patrol",
                    period=datetime.date.today().isoformat()))
        task=patrol.ws()["tasks"][0]
        patrol.call(f'inspection-tasks/{task["id"]}/results',json=dict(deviceCode="P-IMP01",
                     abnormal=True,remark="泵体异响",category="机械故障"))
        def act(client,action):
            order=chief.ws()["orders"][0]
            return client.call(f'work-orders/{order["id"]}/actions',
                               json=dict(action=action,version=order["version"],assignee="tech",note="分岗复核"+action))
        act(chief,"审核通过")
        act(chief,"派单")
        act(tech,"接单")
        act(tech,"开始维修")
        tech.call("pickings",json={"orderId":chief.ws()["orders"][0]["id"],"partCode":"SP-IMP01","bin":"A01","qty":1})
        pick=chief.ws()["pickings"][0]
        path=f'pickings/{pick["id"]}/actions'
        chief.call(path,json={"action":"批准"})
        store.call(path,json={"action":"出库"})
        act(tech,"提交完工")
        act(qa,"退回返修")
        act(tech,"提交完工")
        act(qa,"验收通过")
    workflow=chief.ws()
    warehouse=store.ws()
    check(len(workflow["orders"])==1 and workflow["orders"][0]["status"]=="已验收","Unexpected order")
    check(len(workflow["tasks"])==1 and workflow["tasks"][0]["status"]=="已报修","Unexpected task")
    main_stock=[r for r in warehouse["stock"] if r.get("warehouse","WH01")=="WH01"]
    check(len(main_stock)==1 and main_stock[0]["qty"]==2,"Stock mismatch")
    issues=[line for line in warehouse["ledger"] if line["delta"]==-1]
    check(len(issues)==1,"Issue mismatch")
    extra=multi_warehouse(users,a.new_isolated_run) if a.v3 else {}
    print(json.dumps({"six_logins":True,"login_count":len(accounts),**extra,"order":workflow["orders"][0]["no"],
                      "task":workflow["tasks"][0]["id"],"issue":issues[0]["voucher"],"balance":2}))


if __name__=="__main__":
    main()
