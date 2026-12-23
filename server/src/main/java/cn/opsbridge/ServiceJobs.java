package cn.opsbridge;

import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.slf4j.LoggerFactory;

@Service
class ServiceJobs {
    final Db db;
    final TransactionTemplate tx;
    @Value("${ops.jobs:true}") boolean enabled;
    ServiceJobs(Db db,org.springframework.transaction.PlatformTransactionManager tm){
        this.db=db;this.tx=new TransactionTemplate(tm);
    }
    @Scheduled(initialDelay=30000,fixedDelay=30000)
    void tick(){if(enabled){scan(null);send();}}

    void scan(String caller){
        var today=java.sql.Date.valueOf(LocalDate.now(ZoneId.of("Asia/Shanghai")));
        for(var row:db.rows("select code from device where next_due<=? and lifecycle='已启用'",today)){
            String code=row.get("code").toString();
            if(caller!=null&&!db.allowed(caller,code))continue;
            try{tx.executeWithoutResult(s->maintain(code));}catch(Exception e){
                LoggerFactory.getLogger(getClass()).warn("保养调度待复核 {}",code);
            }
        }
        for(var row:db.rows("select id,device_code from work_order where order_type='FAULT' and status not in ('待验收','已验收')")){
            if(caller!=null&&!db.allowed(caller,row.get("device_code").toString())) continue;
            long id=((Number)row.get("id")).longValue();
            tx.executeWithoutResult(s->signal(id));
        }
    }

    void maintain(String code){
        var matches=db.rows("select next_due,cycle_days from device where code=? and lifecycle='已启用' and next_due<=? for update",code,java.sql.Date.valueOf(LocalDate.now(ZoneId.of("Asia/Shanghai"))));
        if(matches.isEmpty())return;
        var p=matches.getFirst();
        LocalDate due=LocalDate.parse(p.get("next_due").toString());
        int days=((Number)p.get("cycle_days")).intValue();
        if(db.rows("select 1 from maintenance_run where device_code=? and due_on=?",code,due).isEmpty()){
            String chief=db.receiverFor("CHIEF","system",code);
            String no="PM-"+UUID.randomUUID().toString().substring(0,12);
            long id=db.insert("insert into work_order(no,device_code,description,category,status,reporter,order_type) values(?,?,?,'计划保养','待审核','system','MAINT')",
                 no,code,"周期保养 · "+due);
            db.run("insert into maintenance_run values(?,?,?)",code,due,id);
            db.run("insert into order_event(order_id,actor,action,note) values(?,'system','保养调度',?)",id,"计划日期 "+due);
            db.notify(chief,"保养审核 · "+no,id,"WO"+id);
        }
        db.run("update device set next_due=? where code=?",due.plusDays(days),code);
    }

    void signal(long id){
        var w=db.one("select * from work_order where id=? for update",id);
        if(List.of("待验收","已验收").contains(w.get("status")))return;
        long seconds=Duration.between(Instant.parse(w.get("created_at").toString()),Instant.now()).getSeconds();
        boolean waiting=w.get("accepted_at")==null;
        int limit=waiting?300:1800;
        if(seconds<limit-60)return;
        String stage=(waiting?"响应":"修复")+(seconds>limit+300?"升级":seconds>limit?"超时":"即将到期");
        if(!db.rows("select 1 from sla_signal where order_id=? and stage=?",id,stage).isEmpty())return;
        String code=w.get("device_code").toString();
        var targets=db.rows("""
           select username from staff s join device d on s.site_code=d.site_code and (s.area_scope='*' or s.area_scope=d.area)
            where enabled=true and role_code=? and d.code=? order by username""",seconds>limit+300?"LEAD":"CHIEF",code);
        if(targets.isEmpty())return;
        String recipient=targets.getFirst().get("username").toString();
        if(seconds<=limit&&w.get("assignee")!=null&&db.allowed(w.get("assignee").toString(),code))recipient=w.get("assignee").toString();
        db.run("insert into sla_signal(order_id,stage,recipient) values(?,?,?)",id,stage,recipient);
        db.notify(recipient,stage+" · "+w.get("no"),id,"SLA"+id);
    }

    void send(){
        if(!enabled)return;
        for(var row:db.rows("select target from connector_mode order by target")){
            String target=row.get("target").toString();
            for(int i=0;i<100;i++){
                Boolean more=tx.execute(s->deliver(target));
                if(!Boolean.TRUE.equals(more))break;
            }
        }
    }

    // Simulated recipients deduplicate by target and business event, independently of retries.
    public boolean deliver(String target){
        var events=db.rows("select * from bridge_outbox where target=? and state='待发送' order by id limit 1 for update",target);
        if(events.isEmpty())return false;
        var e=events.getFirst();Object id=e.get("id"),key=e.get("event_key");
        db.run("update bridge_outbox set tries=tries+1 where id=?",id);
        String mode=db.one("select mode from connector_mode where target=?",target).get("mode").toString();
        if(mode.equals("断连")){
            db.run("update bridge_outbox set last_error='模拟端断连',state=case when failures>=2 then '待人工补发' else state end,failures=failures+1 where id=?",id);
            return false;
        }
        var prev=db.rows("select receipt from simulated_receipt where target=? and event_key=?",target,key);
        String receipt;
        if(prev.isEmpty()){
            if(target.equals("WECOM")){
                String username=e.get("payload").toString().split(" · ",2)[0];
                var msg=key.toString().startsWith("MSG-")?db.rows("select done,device_code from inbox where username=? and id=?",
                    username,Long.parseLong(key.toString().substring(4))):List.<Map<String,Object>>of();
                if(msg.isEmpty()||Boolean.TRUE.equals(msg.getFirst().get("done"))||
                    msg.getFirst().get("device_code")!=null&&!db.allowed(username,msg.getFirst().get("device_code").toString())){
                    db.run("update bridge_outbox set state='失效' where id=?",id);
                    return true;
                }
            }
            receipt="ACK-"+UUID.randomUUID();
            db.run("insert into simulated_receipt(target,event_key,receipt) values(?,?,?)",target,key,receipt);
            if(mode.equals("回执丢失")){
                db.run("update bridge_outbox set last_error='已模拟送达，未收到回执' where id=?",id);return false;
            }
        }else receipt=prev.getFirst().get("receipt").toString();
        db.run("update bridge_outbox set state='已确认',receipt=? where id=?",receipt,id);
        return true;
    }
}
