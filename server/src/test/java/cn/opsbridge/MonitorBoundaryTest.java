package cn.opsbridge;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import static cn.opsbridge.MonitorService.*;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties={
    "spring.datasource.url=jdbc:h2:mem:monitor_boundary;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
    "ops.jobs=false","MQTT_URL="
})
@ActiveProfiles("test")
@Transactional
class MonitorBoundaryTest {
    @Autowired Db db;
    @Autowired WorkOrders orders;
    @Autowired EnterpriseApi enterprise;
    @Autowired MonitorApi monitor;
    @Autowired ServiceJobs jobs;

    final TestingAuthenticationToken chief=new TestingAuthenticationToken("chief","","ROLE_CHIEF");
    final TestingAuthenticationToken patrol=new TestingAuthenticationToken("patrol","","ROLE_PATROL");
    final TestingAuthenticationToken admin=new TestingAuthenticationToken("admin","","ROLE_ADMIN");
    final TestingAuthenticationToken east=new TestingAuthenticationToken("east","","ROLE_CHIEF");
    final String note="已核查，循环泵流量下降";

    long task(String device,String day){
        return Long.parseLong(orders.schedule("CHIEF",Map.of("deviceCode",device,"period",day,"assignee","patrol")));
    }
    long acknowledged(String point){
        monitor.create(chief,new Point(point,"T-02","水温","℃",50,50,
                new Limits(BigDecimal.valueOf(22),BigDecimal.valueOf(26),3,0)));
        monitor.replay(chief,point);
        long id=asLong(db.one("select active_id from monitor_point where code=?",point).get("active_id"));
        monitor.decide(patrol,id,new Decision("ack",null,null,null));
        return id;
    }
    String inspect(long task,Long alarm){
        Map<String,Object> input=new HashMap<>(Map.of("abnormal",true,"deviceCode","P-01",
                "category","运行异常","remark",note,"priority","紧急","estimate",1200));
        if(alarm!=null)input.put("alarmId",alarm);
        return orders.inspect("patrol","PATROL",task,input);
    }
    Decision joint(long task){
        return new Decision("report",note,"P-01",null,"紧急",task,BigDecimal.valueOf(1200));
    }
    int count(String sql,Object...args){return db.jdbc.queryForObject(sql,Integer.class,args);}
    String byAlarm(long alarm){return (String)db.one("select order_no from monitor_alarm where id=?",alarm).get("order_no");}
    void denied(int expected,Executable operation){
        assertEquals(expected,assertThrows(ResponseStatusException.class,operation).getStatusCode().value());
    }
    void assertOneOrder(long task,long alarm,String no){
        var order=db.one("select * from work_order where task_id=?",task);
        assertEquals(no,order.get("no"));
        assertEquals(no,byAlarm(alarm));
        assertEquals(1,asInt(order.get("review_round")));
        assertEquals("待审核",order.get("status"));
        assertEquals("已报修",db.one("select status from inspection_task where id=?",task).get("status"));
        assertEquals(1,count("select count(*) from inbox where order_id=? and done=false",order.get("id")));
        assertEquals(1,count("select count(*) from order_event where order_id=? and action='关联告警'",order.get("id")));
    }

    @Test @Transactional(propagation=Propagation.NOT_SUPPORTED)
    void t04_03_simultaneousReportsShareOrderAndApproval() throws Exception {
        long task=task("P-01","2032-01-03"),alarm=acknowledged("RACE-03");
        int before=count("select count(*) from work_order");
        var gate=new CyclicBarrier(2);
        try(var threads=Executors.newFixedThreadPool(2)){
            var fromTask=threads.submit(()->{gate.await(5,TimeUnit.SECONDS);return inspect(task,alarm);});
            var fromAlarm=threads.submit(()->{gate.await(5,TimeUnit.SECONDS);return monitor.decide(patrol,alarm,joint(task)).get("result");});
            var no=fromTask.get(12,TimeUnit.SECONDS);
            assertEquals(no,fromAlarm.get(12,TimeUnit.SECONDS));
            assertOneOrder(task,alarm,no);
            assertEquals(before+1,count("select count(*) from work_order"));
            var order=db.one("select * from work_order where no=?",no);
            assertEquals("紧急",order.get("priority"));
            assertEquals(1200,asInt(order.get("estimate")));
        }
    }

    @Test void t04_04_conflictingSourcesCannotMerge(){
        long task=task("P-01","2032-01-04"),alarm=acknowledged("COLLISION-04");
        String first=inspect(task,null);
        String second=(String)monitor.decide(patrol,alarm,new Decision("report",note,"P-01",null)).get("result");
        assertNotEquals(first,second);
        int before=count("select count(*) from work_order");
        var conflict=assertThrows(ResponseStatusException.class,()->inspect(task,alarm));
        assertEquals(409,conflict.getStatusCode().value());
        assertTrue(conflict.getReason().contains("人工核查"));
        denied(409,()->monitor.decide(patrol,alarm,joint(task)));
        denied(409,()->monitor.decide(patrol,alarm,new Decision("link",note,"P-01",first)));
        assertEquals(first,db.one("select no from work_order where task_id=?",task).get("no"));
        assertEquals(second,byAlarm(alarm));
        assertEquals(before,count("select count(*) from work_order"));
    }

    @Test void t04_05_inspectionWithoutFaultKeepsEvidence(){
        long task=task("P-01","2032-01-05"),alarm=acknowledged("NORMAL-05");
        int before=count("select count(*) from work_order");
        String result=orders.inspect("patrol","PATROL",task,Map.of("deviceCode","P-01","abnormal",false,"remark","流量正常"));
        assertEquals("正常",result);
        monitor.decide(patrol,alarm,new Decision("check","环境调整，无需维修",null,null));
        assertEquals("环境调整，无需维修",db.one("select conclusion from monitor_alarm where id=?",alarm).get("conclusion"));
        assertEquals("流量正常",db.one("select remark from inspection_task where id=?",task).get("remark"));
        assertEquals(12,count("select count(*) from monitor_reading where point_code='NORMAL-05'"));
        assertNull(byAlarm(alarm));
        assertEquals(before,count("select count(*) from work_order"));
    }

    @Test void t04_06_linkExistingInspectionWithoutDuplicate(){
        long task=task("P-01","2032-01-06"),alarm=acknowledged("LINK-06");
        String no=inspect(task,null);
        int before=count("select count(*) from work_order");
        for(int i=0;i<2;i++)assertEquals(no,monitor.decide(patrol,alarm,new Decision("link",note,"P-01",no)).get("result"));
        assertOneOrder(task,alarm,no);
        assertEquals(before,count("select count(*) from work_order"));
    }

    @Test void jointReportMayOnlyUseOwnTaskSameAreaAndSameDevice(){
        long task=task("P-01","2032-01-07"),alarm=acknowledged("LIMITS-07");
        int before=count("select count(*) from work_order");
        denied(403,()->monitor.decide(chief,alarm,joint(task)));
        denied(409,()->monitor.decide(patrol,alarm,new Decision("report",note,"T-02",null,"普通",task,null)));
        long other=task("A-03","2032-01-07");
        denied(409,()->monitor.decide(patrol,alarm,new Decision("report",note,"A-03",null,"普通",other,null)));
        db.run("update inspection_task set assignee='other' where id=?",task);
        denied(403,()->inspect(task,alarm));
        assertEquals(before,count("select count(*) from work_order"));
        assertNull(byAlarm(alarm));
    }

    @Test void attachingAnExistingAlertOrderCannotReplaceItsOriginalTask(){
        long task=task("P-01","2032-01-08"),alarm=acknowledged("EXISTING-08");
        String no=(String)monitor.decide(patrol,alarm,new Decision("report",note,"P-01",null)).get("result");
        int before=count("select count(*) from work_order");
        assertEquals(no,inspect(task,alarm));
        long other=task("P-01","2032-01-09");
        denied(409,()->inspect(other,alarm));
        assertEquals(no,db.one("select no from work_order where task_id=?",task).get("no"));
        assertEquals("待巡检",db.one("select status from inspection_task where id=?",other).get("status"));
        assertEquals(before,count("select count(*) from work_order"));
    }

    @SuppressWarnings("unchecked")
    List<Map<String,Object>> rows(Map<String,Object> value,String key){
        return (List<Map<String,Object>>)value.get(key);
    }
    Map<String,Object> timer(String no){
        return rows(enterprise.view(chief),"timers").stream().filter(r->no.equals(r.get("no"))).findFirst().orElseThrow();
    }
    @Test void t13_02_exactlyOnTimeIsNotOverdue(){
        LocalDate day=LocalDate.now(MonitorMetrics.ZONE).minusDays(1);
        Instant created=day.atTime(9,5).atZone(MonitorMetrics.ZONE).toInstant();
        long id=db.insert("""
            insert into work_order(no,device_code,description,category,status,reporter,assignee,created_at,accepted_at,submitted_at)
            values('BOUNDARY-13','P-01','工时核对','其他','待验收','patrol','tech',?,?,?)
            """,Timestamp.from(created),Timestamp.from(created.plusSeconds(300)),Timestamp.from(created.plusSeconds(1800)));
        var before=timer("BOUNDARY-13");
        assertEquals(300,Duration.between(created,Instant.parse(before.get("accepted_at").toString())).getSeconds());
        assertEquals(1800,Duration.between(created,Instant.parse(before.get("submitted_at").toString())).getSeconds());
        assertNull(before.get("resolved_at"));
        jobs.signal(id);
        assertEquals("已验收",orders.advance("qa","QA",id,Map.of("version",1,"action","验收通过","note","已核对时限")));
        jobs.signal(id);
        assertEquals(0,count("select count(*) from sla_signal where order_id=?",id));
        assertEquals(before.get("submitted_at"),timer("BOUNDARY-13").get("submitted_at"));
        var report=monitor.report(chief,day,day.plusDays(1),"A区");
        var details=rows(report,"details").stream().filter(r->"BOUNDARY-13".equals(r.get("no"))).findFirst().orElseThrow();
        assertEquals(new BigDecimal("30.00"),details.get("sla"));
        assertEquals("已核对时限",db.one("select note from order_event where order_id=? and action='验收通过'",id).get("note"));
    }

    void seedEast(){
        monitor.create(east,new Point("EAST-Q","EAST-01","流量","m³/h",18,24,
                new Limits(BigDecimal.valueOf(40),BigDecimal.valueOf(70),3,0)));
        monitor.replay(east,"EAST-Q");
    }
    void revoke(String username){
        enterprise.grant(admin,Map.of("username",username,"site","MAIN","area","*","warehouse","NONE","multi",false));
    }
    void assertSite(TestingAuthenticationToken user,boolean isEast){
        var data=monitor.read(user,"");
        var points=rows(data,"points");
        assertFalse(points.isEmpty());
        assertTrue(points.stream().allMatch(p->(isEast?"EAST":"MAIN").equals(p.get("site"))));
        assertEquals(isEast,points.stream().anyMatch(p->"EAST-Q".equals(p.get("code"))));
        assertEquals(isEast,rows(data,"devices").stream().anyMatch(p->"EAST-01".equals(p.get("code"))));
        assertEquals(isEast,rows(data,"alarms").stream().anyMatch(p->"EAST-Q".equals(p.get("code"))));
        assertFalse(rows(monitor.history(user,isEast?"EAST-Q":"T-01"),"rules").isEmpty());
    }
    @Test void t22_03_siteSwitchReloadsOnlyCurrentScope(){
        seedEast();
        assertSite(chief,false);
        enterprise.switchSite(chief,Map.of("site","EAST"));
        assertSite(chief,true);
        denied(403,()->monitor.history(chief,"T-01"));
        enterprise.switchSite(chief,Map.of("site","MAIN"));
        assertSite(chief,false);
        denied(403,()->monitor.history(chief,"EAST-Q"));
    }
    @Test void t17_06_revokedChiefKeepsMainOnly(){
        seedEast();
        enterprise.switchSite(chief,Map.of("site","EAST"));
        assertSite(chief,true);
        revoke("chief");
        assertSite(chief,false);
        denied(403,()->monitor.history(chief,"EAST-Q"));
        denied(403,()->enterprise.switchSite(chief,Map.of("site","EAST")));
        assertEquals(1,count("select count(*) from config_revision where kind='岗位授权' and subject='chief'"));
    }
    @Test void t22_05_patrolOldPointAndActionsAreForbiddenAfterRevocation(){
        seedEast();
        enterprise.switchSite(patrol,Map.of("site","EAST"));
        assertSite(patrol,true);
        long alarm=asLong(db.one("select active_id from monitor_point where code='EAST-Q'").get("active_id"));
        revoke("patrol");
        assertSite(patrol,false);
        denied(403,()->monitor.history(patrol,"EAST-Q"));
        denied(403,()->monitor.decide(patrol,alarm,new Decision("ack",null,null,null)));
        assertNull(db.one("select acknowledged_ms from monitor_alarm where id=?",alarm).get("acknowledged_ms"));
    }
}
