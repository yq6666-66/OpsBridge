package cn.opsbridge;

import java.time.*;
import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static cn.opsbridge.MonitorService.*;

@SpringBootTest
@ActiveProfiles("test")
@Transactional
class MonitorIntegrationTest {
    @Autowired MonitorService service;
    @Autowired MonitorApi api;
    @Autowired MonitorMetrics metrics;
    @Autowired MonitorMqtt mqtt;
    @Autowired Db db;
    final long start=Instant.parse("2025-04-02T01:00:00Z").toEpochMilli();
    final TestingAuthenticationToken chief=new TestingAuthenticationToken("chief","", "ROLE_CHIEF");
    Reading sample(int n,double v){return new Reading("sample-"+n,Instant.ofEpochMilli(start+n*PERIOD),"水温",BigDecimal.valueOf(v),"℃");}
    String add(int n,double v){return service.receive("T-01",sample(n,v));}
    int alarms(){return db.jdbc.queryForObject("select count(*) from monitor_alarm where point_code='T-01'",Integer.class);}
    long alarm(){return db.jdbc.queryForObject("select active_id from monitor_point where code='T-01'",Long.class);}
    @Test void countsOnceAndIgnoresLateValues(){
        add(0,26);add(1,26.2);add(2,26.4);
        assertEquals("重复",add(2,26.4));
        assertEquals(0,alarms());
        add(3,26.5);add(4,26.8);
        long id=alarm();
        assertEquals("仅历史",service.receive("T-01",new Reading("other",sample(4,25).sampledAt(),"水温",BigDecimal.valueOf(25),"℃")));
        assertEquals(1,alarms());
        add(8,26);add(7,24);add(9,25);
        assertEquals(id,alarm());
        add(10,25);
        assertNull(db.one("select active_id from monitor_point where code='T-01'").get("active_id"));
        assertEquals(1,db.rows("select * from monitor_gap where point_code='T-01'").size());
    }
    @Test void newRuleResetsPendingBreach(){
        add(0,27);add(1,27);
        service.saveRule("T-01",new Limits(BigDecimal.valueOf(21),BigDecimal.valueOf(24),3,1),"chief",start/PERIOD+2);
        add(2,27);add(3,27);assertEquals(0,alarms());
        add(4,27);assertEquals(1,alarms());
        assertEquals(2,db.one("select revision from monitor_alarm where id=?",alarm()).get("revision"));
    }
    @Test void frozenRuleAppliesUntilRecovery(){
        add(0,27);add(1,27);add(2,27);
        service.saveRule("T-01",new Limits(BigDecimal.valueOf(21),BigDecimal.valueOf(24),3,1),"chief",start/PERIOD+3);
        add(3,25);add(4,25);add(5,25);
        assertNull(db.one("select active_id from monitor_point where code='T-01'").get("active_id"));
        add(6,25);
        assertEquals(1,db.one("select consecutive from monitor_point where code='T-01'").get("consecutive"));
    }
    @Test void decidingAnAlarmDoesNotRecoverItOrDuplicateAnOrder(){
        add(0,27);add(1,27);add(2,27);
        long id=alarm();
        api.decide(chief,id,new Decision("ack",null,null,null));
        var report=new Decision("report","水泵异常","P-01",null);
        String order=api.decide(chief,id,report).get("result").toString();
        assertEquals(order,api.decide(chief,id,report).get("result"));
        assertEquals(id,alarm());
        add(3,25);add(4,25);add(5,25);
        assertEquals("待审核",db.one("select status from work_order where no=?",order).get("status"));
    }
    @Test void sixDevicesAndScope(){
        for(String key:List.of("T-01","Q-01","O-01","D-01","L-01","V-01"))api.replay(chief,key);
        assertEquals(6,((List<?>)api.read(chief,"").get("alarms")).size());
        assertEquals(12,((List<?>)api.history(chief,"T-01").get("samples")).size());
        db.run("update staff set area_scope='B区' where username='chief'");
        var points=(List<?>)api.read(chief,"").get("points");
        assertEquals(2,points.size());
        assertThrows(ResponseStatusException.class,()->api.history(chief,"T-01"));
    }
    @Test void emptyAndSummaryScopes(){
        var report=metrics.report("chief","CHIEF",null,null,"空区域");
        assertNull(report.get("faultRate"));
        var summary=metrics.report("chief","SUMMARY",null,null,"");
        assertFalse(summary.containsKey("details"));assertFalse(summary.containsKey("cost"));
    }
    @Test void invalidUnitCannotAdvanceRule(){
        assertThrows(ResponseStatusException.class,()->service.receive("T-01",new Reading("test",Instant.now(),"水温",BigDecimal.TEN,"V")));
    }
    @Test void callbackValidatesTopicBodyAndDuplicate(){
        String topic="opsbridge/"+mqtt.env+"/points/T-01/readings";
        String json="""
          {"messageId":"cb-1","sampledAt":"2025-04-02T01:00:00Z","metric":"水温","value":24.1,"unit":"℃"}
          """;
        var msg=new MqttMessage(json.getBytes(StandardCharsets.UTF_8));
        mqtt.messageArrived(topic.replace("/points/","/other/"),msg);
        mqtt.messageArrived(topic,new MqttMessage(new byte[4097]));
        mqtt.messageArrived(topic,new MqttMessage("invalid".getBytes(StandardCharsets.UTF_8)));
        msg.setRetained(true);
        mqtt.messageArrived(topic,msg);
        assertTrue(db.rows("select * from monitor_reading").isEmpty());
        msg.setRetained(false);
        mqtt.messageArrived(topic,msg);
        mqtt.messageArrived(topic,msg);
        assertEquals(1,db.rows("select * from monitor_reading where message_id='cb-1' and applied").size());
    }
    @Test void metricsRespectLocalMidnightAndRework(){
        LocalDate day=LocalDate.of(2030,1,3);
        Instant at=day.atStartOfDay(MonitorMetrics.ZONE).toInstant();
        db.run("update device set enabled_on=? where code='P-01'",day.minusDays(1));
        long id=db.insert("""
          insert into work_order(no,device_code,description,category,status,reporter,created_at,submitted_at,resolved_at)
          values('TIMED','P-01','故障','运行异常','已验收','chief',?,?,?)
          """,Timestamp.from(at.minusSeconds(60)),Timestamp.from(at.plusSeconds(900)),Timestamp.from(at.plusSeconds(1200)));
        int i=0;
        for(String action:List.of("开始维修","提交完工","退回返修","提交完工")){
            db.run("insert into order_event(order_id,actor,action,note,created_at) values(?,'chief',?,'测试',?)",
                    id,action,Timestamp.from(at.plusSeconds(300L*i++)));
        }
        db.run("""
          insert into work_order(no,device_code,description,category,status,reporter,created_at,order_type)
          values('OTHER','P-01','保养','运行异常','待审核','chief',?,'MAINT')
          """,Timestamp.from(at));
        var report=metrics.report("chief","SUMMARY",day,day,"");
        assertEquals(1,report.get("accepted"));assertEquals(0,report.get("created"));
        assertEquals(new BigDecimal("10.00"),report.get("repairMinutes"));
        assertEquals(new BigDecimal("21.00"),report.get("totalMinutes"));
        var yesterday=metrics.report("chief","SUMMARY",day.minusDays(1),day.minusDays(1),"");
        assertEquals(1,yesterday.get("failed"));assertEquals(0,yesterday.get("accepted"));
    }
    @Test void monthlyExampleChecksApprovedFaultDenominatorAndDurations(){
        LocalDate day=LocalDate.of(2030,2,3);
        Instant at=day.atTime(9,5).atZone(MonitorMetrics.ZONE).toInstant();
        db.run("update device set area='复核区',enabled_on=? where code in ('P-01','P-02','T-02','L-05')",day.minusDays(1));
        long id=db.insert("""
          insert into work_order(no,device_code,description,category,status,reporter,created_at,submitted_at,resolved_at)
          values('MAIN-CASE','P-01','故障','运行异常','已验收','chief',?,?,?)
          """,Timestamp.from(at),Timestamp.from(at.plusSeconds(27*60)),Timestamp.from(at.plusSeconds(30*60)));
        db.run("insert into order_event(order_id,actor,action,note,created_at) values(?,'tech','开始维修','测试',?)",
                id,Timestamp.from(at.plusSeconds(5*60)));
        db.run("insert into order_event(order_id,actor,action,note,created_at) values(?,'tech','提交完工','测试',?)",
                id,Timestamp.from(at.plusSeconds(27*60)));
        var report=metrics.report("chief","CHIEF",day,day,"复核区");
        assertEquals(1,report.get("accepted"));assertEquals(1,report.get("created"));
        assertEquals(new BigDecimal("25.00"),report.get("faultRate"));
        assertEquals(new BigDecimal("22.00"),report.get("repairMinutes"));
        assertEquals(new BigDecimal("30.00"),report.get("totalMinutes"));
        assertEquals(new BigDecimal("27.00"),((Map<?,?>)((List<?>)report.get("details")).getFirst()).get("sla"));
    }
    @Test void backlogAfterOutageCannotAdvance(){
        add(0,27);add(1,27);
        db.run("update monitor_reading set received_ms=sampled_ms where point_code='T-01'");
        assertEquals("仅历史",add(2,27));
        assertEquals(0,alarms());
        service.receive("T-01",new Reading("fresh",Instant.now(),"水温",BigDecimal.valueOf(27),"℃"));
        assertEquals(1,db.rows("select * from monitor_gap where point_code='T-01'").size());
        assertEquals(0,alarms());
    }
}
