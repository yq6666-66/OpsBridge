package cn.opsbridge;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import static cn.opsbridge.Db.*;
import static cn.opsbridge.MonitorService.*;

@RestController
@RequestMapping("/api/v1")
public class MonitorApi {
    private final Db db;
    private final MonitorService monitor;
    private final MonitorMetrics metrics;
    private final MonitorMqtt mqtt;
    private static final Set<String> READERS=Set.of("CHIEF","PATROL","LEAD","QA","TECH","SUMMARY");

    MonitorApi(Db db,MonitorService monitor,MonitorMetrics metrics,MonitorMqtt mqtt){
        this.db=db;this.monitor=monitor;this.metrics=metrics;this.mqtt=mqtt;
    }
    private String role(String actor){
        String role=(String)db.one("select role_code from staff where username=? and enabled=true",actor).get("role_code");
        allow(READERS.contains(role));
        return role;
    }
    private void pointAccess(String actor,String code){
        String device=(String)db.one("select device_code from monitor_point where code=?",code).get("device_code");
        allow(db.allowed(actor,device));
    }
    private static final String SCOPE="""
        join device d on d.code=p.device_code
        join staff s on s.site_code=d.site_code and (s.area_scope='*' or s.area_scope=d.area)
        where s.username=? and s.enabled=true and (?='' or d.area=?)
        """;

    @GetMapping("/monitor")
    @Transactional(readOnly=true)
    public Map<String,Object> read(Authentication a,@RequestParam(defaultValue="") String area){
        String actor=a.getName(),role=role(actor);
        allow(!role.equals("SUMMARY"));
        long now=System.currentTimeMillis();
        var points=db.rows("""
            select p.code,p.device_code as "deviceCode",d.name as "deviceName",d.status as "deviceStatus",d.area,d.site_code as site,
              p.metric,p.unit,p.latest,p.pos_x as x,p.pos_y as y,p.last_sample_ms as "sampledAt",p.consecutive,
              p.active_id as "activeId",p.last_rule as "lastRule",
              r.min_value as low,r.max_value as high,r.revision,r.cycles,r.starts
            from monitor_point p
            join monitor_rule r on p.code=r.point_code and r.revision=(
              select max(u.revision) from monitor_rule u where u.point_code=p.code)
            """+SCOPE+" order by d.area,p.code",actor,area,area);
        for(var p:points){
            var sampled=p.get("sampledAt");
            String state=sampled==null?"暂无读数":now-asLong(sampled)>2*PERIOD?"断报":
                    p.get("activeId")!=null?"告警":asInt(p.get("consecutive"))>0?"越限观察":"正常";
            p.put("state",state);
        }
        var alarms=db.rows("""
            select e.id,e.point_code as code,e.revision,e.direction,e.first_ms as "openedAt",e.last_ms as "lastAt",
                e.peak,e.restored_ms as "restoredAt",e.acknowledged_by as "acknowledgedBy",e.acknowledged_ms as "ackAt",
                e.checked_by as "checkedBy",e.conclusion,
                case when (s.role_code in ('CHIEF','LEAD','QA') or s.username=w.reporter or s.username=w.assignee)
                    and exists(select 1 from device z where z.code=w.device_code and z.area=d.area and z.site_code=d.site_code)
                  then e.order_no else null end as "orderNo"
            from monitor_alarm e join monitor_point p on p.code=e.point_code
            left join work_order w on w.no=e.order_no
            """+SCOPE+" order by case when e.restored_ms is null then 0 else 1 end,e.id desc limit 150",actor,area,area);
        var devices=db.rows("""
            select d.code,d.name,d.area,d.status from device d join staff s on d.site_code=s.site_code
            and (s.area_scope='*' or d.area=s.area_scope) where s.username=? and s.enabled=true
            and (?='' or d.area=?) order by d.code
            """,actor,area,area);
        return Map.of("points",points,"alarms",alarms,"devices",devices,"now",now,"mqtt",mqtt.state());
    }

    @GetMapping("/monitor/{point}/history")
    @Transactional(readOnly=true)
    public Map<String,Object> history(Authentication a,@PathVariable String point){
        allow(!role(a.getName()).equals("SUMMARY"));
        pointAccess(a.getName(),point);
        return Map.of("samples",db.rows("""
            select message_id as "messageId",sampled_ms as "sampledAt",received_ms as "receivedAt",amount,applied,
                   revision,consecutive,alarm_id as "alarmId"
            from monitor_reading where point_code=? order by sampled_ms desc,received_ms desc limit 120
            """,point),"gaps",db.rows("""
            select since_ms as "sinceMs",resumed_ms as "resumedMs" from monitor_gap where point_code=? order by since_ms desc limit 20
            """,point),"rules",db.rows("""
            select revision,starts,min_value as low,max_value as high,cycles,author from monitor_rule
            where point_code=? order by revision desc limit 20
            """,point));
    }

    @PostMapping("/monitor/points")
    @Transactional
    public void create(Authentication a,@RequestBody Point point){
        allow(role(a.getName()).equals("CHIEF") && db.allowed(a.getName(),point.deviceCode()));
        monitor.create(point,a.getName());
    }

    @PostMapping("/monitor/{point}/rules")
    @Transactional
    public void configure(Authentication a,@PathVariable String point,@RequestBody Limits limits){
        allow(role(a.getName()).equals("CHIEF"));
        pointAccess(a.getName(),point);
        db.one("select code from monitor_point where code=? for update",point);
        monitor.saveRule(point,limits,a.getName(),System.currentTimeMillis()/PERIOD+1);
    }

    @PostMapping("/monitor/alarms/{id}")
    public Map<String,Object> decide(Authentication a,@PathVariable long id,@RequestBody Decision input){
        return monitor.decide(a.getName(),role(a.getName()),id,input);
    }

    @PostMapping("/monitor/{point}/samples")
    @Transactional
    public Map<String,String> sample(Authentication a,@PathVariable String point,@RequestBody Reading input){
        allow(monitor.demoEnabled() && role(a.getName()).equals("CHIEF"));
        pointAccess(a.getName(),point);
        return Map.of("result",monitor.receive(point,input));
    }

    @PostMapping("/monitor/{point}/demo")
    @Transactional
    public Map<String,String> replay(Authentication a,@PathVariable String point){
        allow(monitor.demoEnabled() && role(a.getName()).equals("CHIEF"));
        pointAccess(a.getName(),point);
        var p=db.one("select * from monitor_point where code=? for update",point);
        require(p.get("last_cycle")==null,"该测点已有历史，请用模拟器继续采集");
        var r=db.one("select * from monitor_rule where point_code=? and revision=1",point);
        String metric=(String)p.get("metric");
        BigDecimal low=(BigDecimal)r.get("min_value"),high=(BigDecimal)r.get("max_value");
        boolean falling=Set.of("水位","溶解氧","流量").contains(metric);
        long end=System.currentTimeMillis();
        for(int i=0;i<12;i++){
            long ms=end-(11-i)*PERIOD;
            BigDecimal v=low.add(high.subtract(low).multiply(BigDecimal.valueOf(.52+Math.sin(i)*.11)));
            if(i>=9)v=falling?low.subtract(BigDecimal.valueOf(i-8)):high.add(BigDecimal.valueOf((i-8)*.2));
            monitor.receive(point,new Reading("replay-"+ms,Instant.ofEpochMilli(ms),metric,
                    v.setScale(3,java.math.RoundingMode.HALF_UP),(String)p.get("unit")));
        }
        return Map.of("result","已回放 12 个采样周期");
    }

    @GetMapping({"/reports/operations","/monitor/metrics"})
    @Transactional(readOnly=true)
    public Map<String,Object> report(Authentication a,@RequestParam(required=false) LocalDate from,
                                     @RequestParam(required=false) LocalDate to,
                                     @RequestParam(defaultValue="") String area){
        String role=role(a.getName());
        allow(!role.equals("TECH"));
        return metrics.report(a.getName(),role,from,to,area);
    }
}
