package cn.opsbridge;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import static cn.opsbridge.MonitorService.*;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties={"ops.jobs=false","MQTT_URL="})
@ActiveProfiles("test")
@Transactional
class SensorAcceptanceTest {
    @Autowired Db db;
    @Autowired MonitorService service;
    @Autowired MonitorApi api;
    @Autowired MonitorMqtt mqtt;
    @Autowired EnterpriseApi enterprise;
    @Autowired StockApi stock;
    @Autowired OperationsApi operations;
    @Autowired ServiceJobs jobs;
    @Autowired WorkOrders orders;
    final TestingAuthenticationToken chief=new TestingAuthenticationToken("chief","","ROLE_CHIEF");
    final TestingAuthenticationToken summary=new TestingAuthenticationToken("summary","","ROLE_SUMMARY");
    static final Instant BASE=Instant.parse("2025-03-05T01:00:00Z");
    static final LocalDate DAY=LocalDate.of(2030,3,5);
    static final Instant OPEN=DAY.atTime(9,5).atZone(MonitorMetrics.ZONE).toInstant();
    static Reading sample(int n,double value){
        return new Reading("temp-"+n,BASE.plusSeconds(n*60L),"水温",BigDecimal.valueOf(value),"℃");
    }
    static Map<String,Object> point(Db db,String code){
        return db.one("select * from monitor_point where code=?",code);
    }
    void add(int minute,double value){assertEquals("已采纳",service.receive("T-01",sample(minute,value)));}
    long active(){
        add(0,26.2);add(1,26.4);add(2,26.5);
        return asLong(point(db,"T-01").get("active_id"));
    }
    int count(String sql,Object...params){return db.jdbc.queryForObject(sql,Integer.class,params);}
    @SuppressWarnings("unchecked")
    List<Map<String,Object>> rows(Map<String,Object> data,String key){
        return (List<Map<String,Object>>)data.get(key);
    }

    // Each phase has its own JVM and a separate data source. No application server
    // or external broker is required. Commit the first phase before exiting.
    public static void main(String[] args){
        var source=new DriverManagerDataSource("jdbc:h2:file:"+args[0]+";MODE=MySQL;DATABASE_TO_LOWER=TRUE","sa","");
        Flyway.configure().dataSource(source).load().migrate();
        Db db=new Db(new JdbcTemplate(source));
        MonitorService service=new MonitorService(db,null);
        service.demo=true;
        new TransactionTemplate(new DataSourceTransactionManager(source)).executeWithoutResult(status->{
            if(args[1].equals("before")){
                db.run("insert into device(code,name,model,area,status,enabled_on) values('T-02','恒温机组','T','A区','运行',current_date)");
                service.create(new Point("T-01","T-02","水温","℃",30,30,
                        new Limits(BigDecimal.valueOf(22),BigDecimal.valueOf(26),3,0)),"demo");
                service.receive("T-01",sample(0,26.2));
                service.receive("T-01",sample(1,26.4));
                assertEquals(2,asInt(point(db,"T-01").get("consecutive")));
                assertNull(point(db,"T-01").get("active_id"));
            }else{
                assertEquals(2,asInt(point(db,"T-01").get("consecutive")));
                assertEquals("重复",service.receive("T-01",sample(1,26.4)));
                assertEquals(2,asInt(point(db,"T-01").get("consecutive")));
                assertNull(point(db,"T-01").get("active_id"));
                assertEquals("已采纳",service.receive("T-01",sample(2,26.5)));
                assertEquals(3,db.rows("select message_id from monitor_reading").size());
                var alarm=db.one("select id,revision from monitor_alarm");
                assertEquals(alarm.get("id"),point(db,"T-01").get("active_id"));
                assertEquals(1,asInt(alarm.get("revision")));
            }
        });
    }

    @Test void t03_01_restartTwoJvmProcesses(@TempDir Path dir) throws Exception {
        for(String phase:List.of("before","after")){
            Path log=dir.resolve(phase+".txt");
            String java=Path.of(System.getProperty("java.home"),"bin",System.getProperty("os.name").startsWith("Windows")?"java.exe":"java").toString();
            Process child=new ProcessBuilder(java,"-Xmx192m","-cp",System.getProperty("java.class.path"),
                    SensorAcceptanceTest.class.getName(),dir.resolve("db").toAbsolutePath().toString(),phase)
                    .redirectErrorStream(true).redirectOutput(log.toFile()).start();
            try{
                assertTrue(child.waitFor(60,TimeUnit.SECONDS),"子进程超时");
                assertEquals(0,child.exitValue(),()->{
                    try{return Files.readString(log,StandardCharsets.ISO_8859_1);}
                    catch(Exception e){return e.toString();}
                });
                System.out.println("T03-01 "+phase+" JVM "+child.pid()+" exited 0");
            }finally{if(child.isAlive())child.destroyForcibly();}
        }
    }
    @Test void t03_02_confirmationAndRecoveryDoNotCloseRepair(){
        long id=active();
        api.decide(chief,id,new Decision("ack",null,null,null));
        String no=orders.report("patrol","PATROL",Map.of("deviceCode","P-01","description","水泵异常","category","运行异常"),null);
        db.run("update work_order set status='维修中',assignee='tech' where no=?",no);
        api.decide(chief,id,new Decision("link","已核对原工单","P-01",no));
        Object ack=db.one("select acknowledged_ms from monitor_alarm where id=?",id).get("acknowledged_ms");
        assertNotNull(ack);
        add(29,26.0);
        assertEquals(1,asInt(point(db,"T-01").get("consecutive")));
        add(30,25.9);
        assertEquals(id,asLong(point(db,"T-01").get("active_id")));
        assertEquals(2,asInt(point(db,"T-01").get("consecutive")));
        add(31,25.8);
        var e=db.one("select * from monitor_alarm where id=?",id);
        assertEquals(ack,e.get("acknowledged_ms"));
        assertEquals(sample(31,25.8).sampledAt().toEpochMilli(),e.get("restored_ms"));
        assertEquals(no,e.get("order_no"));
        assertNull(point(db,"T-01").get("active_id"));
        assertEquals("维修中",db.one("select status from work_order where no=?",no).get("status"));
    }
    @Test void t03_03_lateNormalDoesNotFillOutage(){
        long alarm=active();
        var points=rows(api.read(chief,"A区"),"points");
        assertTrue(points.stream().anyMatch(p->"T-01".equals(p.get("code")) && "断报".equals(p.get("state"))));
        add(7,27.1);
        var before=point(db,"T-01");
        assertEquals("仅历史",service.receive("T-01",sample(5,25.9)));
        var after=point(db,"T-01");
        assertEquals(before,after);
        assertEquals(alarm,after.get("active_id"));
        assertEquals(0,asInt(after.get("consecutive")));
        assertEquals(new BigDecimal("27.10000"),after.get("latest"));
        var history=api.history(chief,"T-01");
        var gap=rows(history,"gaps").getFirst();
        assertEquals(BASE.plusSeconds(240).toEpochMilli(),gap.get("sinceMs"));
        assertEquals(BASE.plusSeconds(420).toEpochMilli(),gap.get("resumedMs"));
        var late=rows(history,"samples").stream().filter(r->"temp-5".equals(r.get("messageId"))).findFirst().orElseThrow();
        assertEquals(false,late.get("applied"));
        assertTrue(asLong(late.get("receivedAt"))>asLong(late.get("sampledAt")));
        assertEquals(1,count("select count(*) from monitor_alarm where point_code='T-01' and restored_ms is null"));
    }
    @Test void t03_04_waterLevelEndpointAndThreeLows(){
        for(int i=0;i<4;i++){
            service.receive("L-01",new Reading("level-"+i,BASE.plusSeconds(60L*i),"水位",BigDecimal.valueOf(100-i),"cm"));
            var p=point(db,"L-01");
            if(i<3){
                assertEquals(i,asInt(p.get("consecutive")));
                assertNull(p.get("active_id"));
            }
        }
        var alarm=db.one("select * from monitor_alarm where point_code='L-01'");
        assertEquals(point(db,"L-01").get("active_id"),alarm.get("id"));
        assertEquals(-1,asInt(alarm.get("direction")));
        assertEquals(1,asInt(alarm.get("revision")));
        assertEquals(97,asInt(alarm.get("peak")));
        assertEquals(BASE.plusSeconds(180).toEpochMilli(),alarm.get("first_ms"));
    }
    @Test void t03_05_invalidTopicAndUnitDuringBreach(){
        add(0,26.2);add(1,26.4);
        var before=point(db,"T-01");
        String json="""
            {"messageId":"bad","sampledAt":"2025-03-05T01:02:00Z","metric":"水温","value":26.5,"unit":"℃"}
            """;
        for(boolean wrongTopic:List.of(true,false)){
            String topic="opsbridge/"+mqtt.env+(wrongTopic?"/other/":"/points/")+"T-01/readings";
            mqtt.messageArrived(topic,new MqttMessage((wrongTopic?json:json.replace("℃","V")).getBytes(StandardCharsets.UTF_8)));
            assertEquals(before,point(db,"T-01"));
            assertEquals(2,count("select count(*) from monitor_reading where point_code='T-01'"));
            assertEquals(0,count("select count(*) from monitor_alarm where point_code='T-01'"));
        }
        add(2,26.5);
        assertNotNull(point(db,"T-01").get("active_id"));
    }

    static Timestamp stamp(Instant origin,int minutes){return Timestamp.from(origin.plusSeconds(60L*minutes));}
    long order(String no,Instant start,String status,Integer accepted,Integer submitted,Integer resolved){
        db.run("update device set area='时效区',enabled_on=? where code='P-01'",DAY.minusDays(100));
        return db.insert("""
            insert into work_order(no,device_code,description,category,status,reporter,assignee,created_at,accepted_at,submitted_at,resolved_at)
            values(?,'P-01','人工报修','运行异常',?,'patrol','tech',?,?,?,?)
            """,no,status,stamp(start,0),accepted==null?null:stamp(start,accepted),
                submitted==null?null:stamp(start,submitted),resolved==null?null:stamp(start,resolved));
    }
    void event(long id,Instant start,int minutes,String action,String note){
        db.run("insert into order_event(order_id,actor,action,note,created_at) values(?,?,?,?,?)",id,
                Set.of("退回返修","验收通过").contains(action)?"qa":"tech",action,note,stamp(start,minutes));
    }
    Map<String,Object> report(LocalDate first,LocalDate last){return api.report(chief,first,last,"时效区");}
    Map<String,Object> timer(String no){
        return rows(enterprise.view(chief),"timers").stream().filter(r->no.equals(r.get("no"))).findFirst().orElseThrow();
    }
    long seconds(Map<String,Object> row,String field){
        return Duration.between(Instant.parse(row.get("created_at").toString()),Instant.parse(row.get(field).toString())).getSeconds();
    }
    @Test void t08_02_noDenominatorVersusNoFailures(){
        assertNull(report(DAY,DAY).get("faultRate"));
        db.run("update device set area='时效区',enabled_on=? where code='P-01'",DAY);
        assertEquals(new BigDecimal("0.00"),report(DAY,DAY).get("faultRate"));
    }
    @Test void t08_03_midnightAndFortyMinuteRework(){
        Instant from=DAY.atTime(23,50).atZone(MonitorMetrics.ZONE).toInstant();
        long id=order("NIGHT",from,"已验收",2,35,40);
        event(id,from,4,"开始维修","开始");
        event(id,from,10,"提交完工","零点首次提交");
        event(id,from,20,"退回返修","复测失败");
        event(id,from,35,"提交完工","复测通过");
        event(id,from,40,"验收通过","确认");
        LocalDate tomorrow=DAY.plusDays(1);
        var both=report(DAY,tomorrow);
        assertEquals(1,both.get("created"));assertEquals(1,both.get("accepted"));
        assertEquals(new BigDecimal("40.00"),both.get("totalMinutes"));
        assertEquals(1,rows(both,"details").size());
        var trend=new ArrayList<>((Collection<?>)both.get("trend"));
        var a=(MonitorMetrics.Bucket)trend.get(0);
        var b=(MonitorMetrics.Bucket)trend.get(1);
        assertEquals(DAY.toString(),a.date);assertEquals(1,a.created);assertEquals(0,a.accepted);
        assertEquals(tomorrow.toString(),b.date);assertEquals(0,b.created);assertEquals(1,b.accepted);
        assertNull(report(DAY,DAY).get("totalMinutes"));
        assertEquals(new BigDecimal("40.00"),report(tomorrow,tomorrow).get("totalMinutes"));
    }
    @Test void t08_04_summaryDoesNotExposeOrdersOrCosts(){
        long id=order("HIDDEN",OPEN,"已验收",3,27,30);
        var summaryReport=api.report(summary,DAY,DAY,"时效区");
        assertEquals(1,summaryReport.get("accepted"));
        assertFalse(summaryReport.containsKey("cost"));assertFalse(summaryReport.containsKey("details"));
        var workspace=operations.workspace(summary);
        assertTrue(rows(workspace,"orders").isEmpty());assertTrue(rows(workspace,"events").isEmpty());
        assertEquals(403,assertThrows(ResponseStatusException.class,()->stock.cost(summary,id)).getStatusCode().value());
        assertEquals(403,assertThrows(ResponseStatusException.class,()->stock.materials(summary,30)).getStatusCode().value());
    }

    @Test void t13_01_threeMinuteResponseAndTwentySevenMinuteRepairSla(){
        long id=order("MAIN-SLA",OPEN,"已验收",3,27,30);
        event(id,OPEN,3,"接单","接单");
        event(id,OPEN,5,"开始维修","开工");
        event(id,OPEN,27,"提交完工","完工");
        event(id,OPEN,30,"验收通过","验收");
        var timeline=timer("MAIN-SLA");
        assertEquals(180,seconds(timeline,"accepted_at"));
        assertTrue(seconds(timeline,"accepted_at")<=300);
        assertEquals(1620,seconds(timeline,"submitted_at"));
        assertTrue(seconds(timeline,"submitted_at")<=1800);
        var detail=rows(report(DAY,DAY),"details").getFirst();
        assertEquals(new BigDecimal("22.00"),detail.get("repair"));
        assertEquals(new BigDecimal("27.00"),detail.get("sla"));
        assertEquals(new BigDecimal("30.00"),detail.get("elapsed"));
    }
    @Test void t13_03_responseReminderEscalationAndStop(){
        long id=order("WAIT",OPEN,"待接单",null,null,null);
        for(int elapsed:List.of(270,350,670)){
            db.run("update work_order set created_at=? where id=?",Timestamp.from(Instant.now().minusSeconds(elapsed)),id);
            jobs.signal(id);jobs.signal(id);
        }
        assertEquals(3,count("select count(*) from sla_signal where order_id=? and sent_at is not null",id));
        for(var entry:Map.of("响应即将到期","tech","响应超时","chief","响应升级","lead").entrySet()){
            var stage=db.one("select recipient from sla_signal where order_id=? and stage=?",id,entry.getKey());
            assertEquals(entry.getValue(),stage.get("recipient"));
            assertEquals(1,count("select count(*) from inbox where order_id=? and username=? and title=? and done=false",
                    id,entry.getValue(),entry.getKey()+" · WAIT"));
        }
        assertEquals("已接单",orders.advance("tech","TECH",id,Map.of("action","接单","version",1,"note","接单")));
        jobs.signal(id);
        assertEquals(0,count("select count(*) from inbox where ref=? and done=false","SLA"+id));
        assertEquals(3,count("select count(*) from sla_signal where order_id=?",id));
    }
    @Test void t13_04_returnAtThirtyTwoMinutesResumesOriginalClock(){
        Instant start=Instant.now().minusSeconds(32*60L);
        long id=order("WO-RE-001",start,"待验收",5,30,null);
        jobs.signal(id);
        assertEquals(0,count("select count(*) from sla_signal where order_id=?",id));
        assertEquals("维修中",orders.advance("qa","QA",id,Map.of("action","退回返修","version",1,"note","复测仍有渗漏")));
        jobs.signal(id);jobs.signal(id);
        assertNull(timer("WO-RE-001").get("submitted_at"));
        var back=db.one("select created_at,note from order_event where order_id=? and action='退回返修'",id);
        assertEquals("复测仍有渗漏",back.get("note"));
        long elapsed=Duration.between(Instant.parse(timer("WO-RE-001").get("created_at").toString()),
                Instant.parse(back.get("created_at").toString())).toSeconds();
        // Database CURRENT_TIMESTAMP may truncate fractions to whole seconds.
        assertEquals(32,Math.round(elapsed/60.0));
        assertEquals(2,Math.round((elapsed-1800)/60.0));
        assertEquals("chief",db.one("select recipient from sla_signal where order_id=? and stage='修复超时'",id).get("recipient"));
    }
    @Test void t13_05_resubmissionAndBothOpinions(){
        long id=order("WO-RE-001",OPEN,"已验收",5,35,37);
        event(id,OPEN,7,"开始维修","首次维修");
        event(id,OPEN,30,"提交完工","初次提交");
        event(id,OPEN,32,"退回返修","渗漏");
        event(id,OPEN,35,"提交完工","第二次提交");
        event(id,OPEN,37,"验收通过","复测正常");
        var all=report(DAY,DAY);
        assertEquals(1,all.get("failed"));
        var detail=rows(all,"details").getFirst();
        assertEquals(new BigDecimal("26.00"),detail.get("repair"));
        assertEquals(new BigDecimal("35.00"),detail.get("sla"));
        assertEquals(new BigDecimal("37.00"),detail.get("elapsed"));
        assertEquals(300,seconds(timer("WO-RE-001"),"submitted_at")-1800);
        assertEquals(2,count("select count(*) from order_event where order_id=? and action='提交完工'",id));
        assertEquals(List.of("渗漏","复测正常"),db.jdbc.queryForList(
                "select note from order_event where order_id=? and actor='qa' order by id",String.class,id));
    }
}
