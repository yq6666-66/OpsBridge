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

    def call(self, path, **kw):
        response=self.session.request("POST" if kw else "GET", self.root+"/"+path,
                                      headers={"Idempotency-Key":str(uuid4())},timeout=20,**kw)
        response.raise_for_status()
        if not response.content:
            return None
        if "application/json" in response.headers.get("Content-Type",""):
            return response.json()
        return response.content

    def ws(self):
        return self.call("workspace")


def main():
    p=argparse.ArgumentParser()
    p.add_argument("state",type=Path)
    p.add_argument("--new-isolated-run",action="store_true")
    a=p.parse_args()
    cfg=read(a.state/"config.json")
    projects={"opsbridge_delivery_test","opsbridge_delivery_test_upgrade",
              "opsbridge_delivery_test_final","opsbridge_delivery_test_rc2",
              "opsbridge_delivery_test_rc2_upgrade","opsbridge_delivery_test_rc3",
              "opsbridge_delivery_test_rc4"}
    check(cfg["OB_PROJECT"] in projects and cfg["OB_LISTEN"]=="127.0.0.1",
          "Dedicated loopback test project required")
    root="https://127.0.0.1:"+cfg["OB_PORT"]+"/api/v1"
    accounts=["admin","chief","tech","store","patrol","qa1"]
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
                users["admin"].call("users",json=dict(username=name,name="Test "+name,role="QA" if name=="qa1" else name.upper(),
                                                        department="Test",password=initial))
            session=Client(root,name,initial,a.state)
            check(session.change,"Set up a fresh delivery test project")
            session.call("password",json={"current":initial,"replacement":passwords[name]})
        users[name]=Client(root,name,passwords[name],a.state)
        check(not users[name].change,"Unexpected password prompt")
    admin,chief,tech,store,patrol,qa=[users[x] for x in accounts]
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
    check(len(warehouse["stock"])==1 and warehouse["stock"][0]["qty"]==2,"Stock mismatch")
    issues=[line for line in warehouse["ledger"] if line["delta"]==-1]
    check(len(issues)==1,"Issue mismatch")
    print(json.dumps({"six_logins":True,"order":workflow["orders"][0]["no"],
                      "task":workflow["tasks"][0]["id"],"issue":issues[0]["voucher"],"balance":2}))


if __name__=="__main__":
    main()
