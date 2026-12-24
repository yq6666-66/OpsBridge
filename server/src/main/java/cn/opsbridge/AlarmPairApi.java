package cn.opsbridge;

import java.util.*;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import static cn.opsbridge.Db.*;
import static cn.opsbridge.StockAccounting.asLong;

/** Opt-in policy. Never let work-order failures roll back a sensor sample. */
@RestController
@RequestMapping("/api/v1/alarm-pairs")
class AlarmPairApi {
    final Db db;
    final WorkOrders orders;
    final TransactionTemplate tx;
    @Value("${ops.jobs:true}") boolean enabled;
    AlarmPairApi(Db db,WorkOrders orders,PlatformTransactionManager manager){
        this.db=db;this.orders=orders;this.tx=new TransactionTemplate(manager);
    }
    private void check(String user,String point){
        allow(!db.rows("""
            select p.code from monitor_point p join device d on d.code=p.device_code
            join staff u on d.site_code=u.site_code and (u.area_scope='*' or u.area_scope=d.area)
            where u.enabled=true and u.role_code='CHIEF' and u.username=? and p.code=?
            """,user,point).isEmpty());
    }
    @GetMapping("/{point}")
    Map<String,Object> read(Authentication auth,@PathVariable String point){
        check(auth.getName(),point);
        var found=db.rows("select second_point as companion,enabled,revision from alarm_pair where first_point=?",point);
        if(found.isEmpty())return Map.of("revision",0,"enabled",false);
        check(auth.getName(),found.getFirst().get("companion").toString());
        return found.getFirst();
    }
    @PostMapping("/{point}")
    @Transactional
    Map<String,Object> configure(Authentication auth,@PathVariable String point,@RequestBody Map<String,Object> body){
        String actor=auth.getName(),other=text(body,"companion");
        check(actor,point);
        check(actor,other);
        require(body.get("enabled") instanceof Boolean,"请指定是否启用");
        var points=db.rows("""
            select p.code,d.area from monitor_point p join device d on d.code=p.device_code
            where p.code in (?,?) order by p.code for update
            """,point,other);
        require(points.size()==2 && points.getFirst().get("area").equals(points.getLast().get("area")),"请选择同区域另一测点");
        var old=db.rows("select revision from alarm_pair where first_point=? for update",point);
        int revision=old.isEmpty()?0:(int)old.getFirst().get("revision");
        require(Objects.equals(body.get("revision"),revision),"规则已更新，请刷新");
        db.run("""
            insert into alarm_pair(first_point,second_point,owner_name,enabled,revision) values(?,?,?,?,?)
            on duplicate key update second_point=?,owner_name=?,enabled=?,revision=?
            """,point,other,actor,body.get("enabled"),revision+1,other,actor,body.get("enabled"),revision+1);
        return Map.of("revision",revision+1,"result","联合规则已保存");
    }

    @PostMapping("/{point}/evaluate")
    @Transactional
    Map<String,Object> test(Authentication auth,@PathVariable String point){
        check(auth.getName(),point);
        var r=db.one("select second_point from alarm_pair where first_point=? and enabled=true",point);
        check(auth.getName(),r.get("second_point").toString());
        return Map.of("result",evaluate(point));
    }

    @Scheduled(initialDelay=15000,fixedDelay=15000)
    void poll(){
        if(!enabled)return;
        for(var rule:db.rows("select first_point from alarm_pair where enabled=true")){
            String code=rule.get("first_point").toString();
            try{tx.executeWithoutResult(status->evaluate(code));}
            catch(RuntimeException ex){LoggerFactory.getLogger(getClass()).warn("联合告警待核查 {} {}",code,ex.getClass().getSimpleName());}
        }
    }
    private String evaluate(String first){
        var rule=db.one("select * from alarm_pair where first_point=? and enabled=true",first);
        String other=text(rule,"second_point"),owner=text(rule,"owner_name");
        var pair=db.rows("""
            select p.code,p.device_code,p.active_id,p.last_sample_ms,d.area from monitor_point p
            join device d on d.code=p.device_code where p.code in (?,?) order by p.code for update
            """,first,other);
        var current=db.one("select * from alarm_pair where first_point=? for update",first);
        if(!rule.get("revision").equals(current.get("revision")))return "规则已更新";
        db.one("select username from staff where username=? for update",owner);
        check(owner,first);
        check(owner,other);
        require(pair.size()==2&&pair.getFirst().get("area").equals(pair.getLast().get("area")),"设备归属已变更");
        long since=System.currentTimeMillis()-2*MonitorService.PERIOD;
        if(pair.stream().anyMatch(p->p.get("active_id")==null||asLong(p.get("last_sample_ms"))<since))return "尚未同时触发或测点已断报";
        var main=pair.getFirst().get("code").equals(first)?pair.getFirst():pair.getLast();
        var companion=main==pair.getFirst()?pair.getLast():pair.getFirst();
        long a=asLong(main.get("active_id")),b=asLong(companion.get("active_id"));
        var alarm=db.one("select * from monitor_alarm where id=? for update",a);
        if(alarm.get("order_no")!=null)return "已关联工单";
        if(alarm.get("checked_by")!=null||alarm.get("acknowledged_by")!=null)return "已进入人工核查";
        String device=text(main,"device_code");
        var open=db.rows("""
            select id,no from work_order where device_code=? and order_type='FAULT'
            and status not in ('已验收','待验收') order by id desc limit 2 for update
            """,device);
        if(open.size()>1)return "多张在办工单，请人工核查";
        String note="联合告警 "+first+" #"+a+" + "+other+" #"+b+" · 规则 v"+rule.get("revision");
        String no=open.isEmpty()?orders.report(owner,"CHIEF",Map.of("description",note,"category","运行异常","deviceCode",device),null):
            text(open.getFirst(),"no");
        db.run("insert into alarm_pair_run(first_alarm,second_alarm,owner_name,revision,order_no) values(?,?,?,?,?)",a,b,owner,rule.get("revision"),no);
        db.run("update monitor_alarm set order_no=? where id=?",no,a);
        db.run("insert into order_event(order_id,actor,action,note) select id,?,'规则关联',? from work_order where no=?",owner,note,no);
        return "已关联 "+no;
    }
}
