package cn.opsbridge;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import static cn.opsbridge.Db.*;

@Service
public class MonitorService {
    private final Db db;
    private final WorkOrders orders;
    @Value("${ops.demo:false}") boolean demo;
    @Value("${ops.seed:false}") boolean seed;
    static final long PERIOD = 60000L;

    MonitorService(Db db, WorkOrders orders) { this.db=db; this.orders=orders; }

    public record Reading(String messageId, Instant sampledAt, String metric, BigDecimal value, String unit) {}
    public record Limits(BigDecimal low, BigDecimal high, int cycles, int revision) {}
    public record Point(String code,String deviceCode,String metric,String unit,int x,int y,Limits limits) {}
    boolean demoEnabled(){return demo;}
    public record Decision(String action,String note,String deviceCode,String orderNo,String priority,Long taskId,BigDecimal estimate) {
        public Decision(String action,String note,String deviceCode,String orderNo,String priority){this(action,note,deviceCode,orderNo,priority,null,null);}
        public Decision(String action,String note,String deviceCode,String orderNo){this(action,note,deviceCode,orderNo,"普通");}
    }
    record Rule(int revision, BigDecimal low, BigDecimal high, int cycles) {}
    static long asLong(Object x){return ((Number)x).longValue();}
    static int asInt(Object x){return ((Number)x).intValue();}

    @Order(100)
    @EventListener(ApplicationReadyEvent.class)
    @Transactional
    public void seedDemo(){
        if(!(demo && seed)) return;
        for(String spec:List.of(
                "T-01 T-02 水温 ℃ 22 26 38 28",
                "Q-01 P-01 流量 m³/h 40 70 17 28",
                "O-01 A-03 溶解氧 mg/L 6 12 63 28",
                "D-01 F-04 压差 kPa 0 40 17 74",
                "L-01 L-05 水位 cm 100 160 84 28",
                "V-01 E-06 电压 V 205 235 38 74")){
            String[] s=spec.split(" ");
            if(!db.rows("select code from device where code=? for update",s[1]).isEmpty()
                    && db.rows("select code from monitor_point where code=?",s[0]).isEmpty()){
                create(new Point(s[0],s[1],s[2],s[3],Integer.parseInt(s[6]),Integer.parseInt(s[7]),
                        new Limits(new BigDecimal(s[4]),new BigDecimal(s[5]),3,0)),"demo");
            }
        }
    }

    private static boolean valid(BigDecimal v) {
        return v!=null && v.scale()<=5 && v.abs().compareTo(BigDecimal.TEN.pow(12))<0;
    }

    void create(Point p,String author){
        require(p.code()!=null && p.code().matches("[A-Z0-9_-]{1,40}")
                && p.metric()!=null && !p.metric().isBlank() && p.metric().length()<=50
                && p.unit()!=null && !p.unit().isBlank() && p.unit().length()<=16
                && p.x()>=0 && p.x()<=100 && p.y()>=0 && p.y()<=100,"请核对测点编码、指标、单位和坐标");
        db.run("insert into monitor_point(code,device_code,metric,unit,pos_x,pos_y) values(?,?,?,?,?,?)",
                p.code(),p.deviceCode(),p.metric(),p.unit(),p.x(),p.y());
        saveRule(p.code(),p.limits(),author,0);
    }

    void saveRule(String point, Limits l,String author,long starts){
        require(l!=null && valid(l.low()) && valid(l.high()) && l.low().compareTo(l.high())<0
                && l.cycles()>=1 && l.cycles()<=60,"上下限或连续次数无效");
        int rev=db.jdbc.queryForObject("select coalesce(max(revision),0) from monitor_rule where point_code=?",Integer.class,point);
        require(l.revision()==rev,"规则版本已变化，请刷新核对");
        db.run("insert into monitor_rule(point_code,revision,starts,min_value,max_value,cycles,author) values(?,?,?,?,?,?,?)",
                point,rev+1,starts,l.low(),l.high(),l.cycles(),author);
    }

    private Rule rule(String code,long cycle,Object frozen){
        var r = frozen==null ?
            db.one("select * from monitor_rule where point_code=? and starts<=? order by revision desc limit 1",code,cycle):
            db.one("select * from monitor_rule where point_code=? and revision=?",code,frozen);
        return new Rule(asInt(r.get("revision")),(BigDecimal)r.get("min_value"),(BigDecimal)r.get("max_value"),asInt(r.get("cycles")));
    }

    @Transactional
    public String receive(String code, Reading sample){
        long now=System.currentTimeMillis();
        require(sample!=null && sample.messageId()!=null && sample.messageId().matches("[A-Za-z0-9._:-]{1,96}")
                && sample.sampledAt()!=null && sample.sampledAt().getEpochSecond()>=0
                && !sample.sampledAt().isAfter(Instant.now())
                && valid(sample.value()),"无效采样时间、编号或读数");
        long ms=sample.sampledAt().toEpochMilli(), cycle=ms/PERIOD;
        var p=db.one("select * from monitor_point where code=? for update",code);
        require(code.equals(p.get("code")) && p.get("unit").equals(sample.unit()) && p.get("metric").equals(sample.metric()),"指标或单位不匹配");
        BigDecimal v=sample.value();
        var old=db.rows("select sampled_ms,amount from monitor_reading where point_code=? and message_id=?",code,sample.messageId());
        if(!old.isEmpty()){
            require(asLong(old.getFirst().get("sampled_ms"))==ms &&
                    ((BigDecimal)old.getFirst().get("amount")).compareTo(v)==0,"消息编号与原内容冲突");
            return "重复";
        }
        long previous=p.get("last_cycle")==null?-1:asLong(p.get("last_cycle"));
        boolean apply=cycle>previous;
        // A delayed backlog cannot silently repair an outage. The demo alone permits
        // historical series replayed together, including a one-time empty-point seed.
        if(apply && now-ms>2*PERIOD){
            apply=demo && (previous<0 || !db.rows("""
                    select 1 from monitor_reading where point_code=? and sampled_ms=? and applied=true and received_ms>=?
                    """,code,p.get("last_sample_ms"),now-2*PERIOD).isEmpty());
        }
        Long alarm=p.get("active_id")==null?null:asLong(p.get("active_id"));
        Map<String,Object> event=alarm==null?null:db.one("select * from monitor_alarm where id=? for update",alarm);
        Rule rule=rule(code,cycle,apply && event!=null?event.get("revision"):null);
        int count=0;
        if(apply){
            boolean contiguous=previous==cycle-1 && Objects.equals(p.get("last_rule"),rule.revision());
            if(previous>=0 && ms-asLong(p.get("last_sample_ms"))>2*PERIOD)
                db.run("insert into monitor_gap values(?,?,?)",code,asLong(p.get("last_sample_ms"))+2*PERIOD,ms);
            int direction=v.compareTo(rule.high())>0?1:(v.compareTo(rule.low())<0?-1:0);
            if(contiguous && asInt(p.get("direction"))==direction) count=asInt(p.get("consecutive"));
            if(event==null){
                count=direction==0?0:count+1;
                if(count>=rule.cycles()){
                    alarm=db.insert("insert into monitor_alarm(point_code,revision,direction,peak,first_ms,last_ms) values(?,?,?,?,?,?)",
                        code,rule.revision(),direction,v,ms,ms);
                    count=0;
                }
            }else{
                count=direction==0?count+1:0;
                if(count>=rule.cycles()){
                    db.run("update monitor_alarm set restored_ms=? where id=?",ms,alarm);
                    count=0;
                }else if(direction==asInt(event.get("direction"))){
                    BigDecimal peak=(BigDecimal)event.get("peak");
                    db.run("update monitor_alarm set last_ms=?, peak=? where id=?",ms,direction>0?v.max(peak):v.min(peak),alarm);
                }
            }
            db.run("update monitor_point set last_cycle=?,last_sample_ms=?,latest=?,last_rule=?,direction=?,consecutive=?,active_id=? where code=?",
                cycle,ms,v,rule.revision(),direction,count,direction==0 && count==0?null:alarm,code);
        }
        db.run("insert into monitor_reading(point_code,message_id,sampled_ms,received_ms,amount,applied,revision,consecutive,alarm_id) values(?,?,?,?,?,?,?,?,?)",
                code,sample.messageId(),ms,now,v,apply,rule.revision(),count,apply?alarm:null);
        return apply?"已采纳":"仅历史";
    }

    @Transactional
    public Map<String,Object> decide(String actor,String role,long alarmId,Decision input){
        allow(Set.of("CHIEF","PATROL").contains(role));
        if(input.taskId()!=null){
            require("report".equals(input.action()) && input.taskId()>0 && input.deviceCode()!=null &&
                    input.note()!=null && (input.orderNo()==null || input.orderNo().isBlank()),"请核对联合报修来源");
            return Map.of("result",orders.inspect(actor,role,input.taskId(),Map.of("deviceCode",input.deviceCode(),
                "remark",input.note(),"priority",Objects.toString(input.priority(),"普通"),
                "estimate",Objects.requireNonNullElse(input.estimate(),BigDecimal.ZERO),
                "category","运行异常","abnormal",true,"alarmId",alarmId)));
        }
        var alarm=db.one("select * from monitor_alarm where id=? for update",alarmId);
        String code=(String)alarm.get("point_code");
        String device=(String)db.one("select device_code from monitor_point where code=?",code).get("device_code");
        allow(db.allowed(actor,device));
        if("ack".equals(input.action())){
            if(alarm.get("acknowledged_ms")==null)
                db.run("update monitor_alarm set acknowledged_ms=?,acknowledged_by=? where id=?",System.currentTimeMillis(),actor,alarmId);
            return Map.of("result","已确认");
        }
        require(alarm.get("acknowledged_ms")!=null,"请先确认告警");
        require(input.note()!=null && !input.note().isBlank() && input.note().length()<=500,"请填写现场核查结论");
        String no=null;
        if(alarm.get("checked_by")!=null){
            String conflict="该告警已有不同处理记录，请人工核查原单";
            require(input.note().equals(alarm.get("conclusion")) && Objects.equals(actor,alarm.get("checked_by")),conflict);
            if(alarm.get("order_no")==null)require("check".equals(input.action()),conflict);
            else {
                require("report".equals(input.action()) ||
                    "link".equals(input.action()) && alarm.get("order_no").equals(input.orderNo()),conflict);
                String target=(String)db.one("select device_code from work_order where no=?",alarm.get("order_no")).get("device_code");
                allow(db.allowed(actor,target));
                require(target.equals(input.deviceCode()),conflict);
            }
            return Map.of("result",Objects.toString(alarm.get("order_no"),"已核查"));
        }
        // An automated link is evidence, not a human confirmation. Keep it when checked.
        if(alarm.get("order_no")!=null){
            require("check".equals(input.action())||("link".equals(input.action())&&alarm.get("order_no").equals(input.orderNo())),
                    "已由联合规则关联，请记录核查结论");
            no=(String)alarm.get("order_no");
            allow(db.allowed(actor,(String)db.one("select device_code from work_order where no=?",no).get("device_code")));
        }else if("report".equals(input.action()) || "link".equals(input.action())){
            String target=input.deviceCode();
            allow(target!=null && db.allowed(actor,target));
            require(!db.rows("select a.code from device a join device b on a.site_code=b.site_code and a.area=b.area where a.code=? and b.code=?",device,target).isEmpty(),"故障设备不属于测点所在区域");
            if("report".equals(input.action())){
                no=orders.report(actor,role,Map.of("description",code+" 告警 #"+alarmId+" · "+input.note(),
                    "deviceCode",target,"category","运行异常","priority",Objects.toString(input.priority(),"普通"),
                    "estimate",Objects.requireNonNullElse(input.estimate(),BigDecimal.ZERO)),null);
            }else{
                no=input.orderNo();
                var existing=db.one("select id,reporter,device_code,order_type from work_order where no=? for update",no);
                allow(role.equals("CHIEF") || actor.equals(existing.get("reporter")));
                require("FAULT".equals(existing.get("order_type")) && target.equals(existing.get("device_code")),"请关联核查设备的故障工单");
                orders.log(asLong(existing.get("id")),actor,"关联告警",code+" #"+alarmId+" · "+input.note());
            }
        }else require("check".equals(input.action()),"未知核查动作");
        db.run("update monitor_alarm set checked_by=?,conclusion=?,order_no=? where id=?",actor,input.note(),no,alarmId);
        return Map.of("result",no==null?"已核查":no);
    }
}
