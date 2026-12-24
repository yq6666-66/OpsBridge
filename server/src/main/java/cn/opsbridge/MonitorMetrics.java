package cn.opsbridge;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.stereotype.Service;
import static cn.opsbridge.Db.*;

@Service
public class MonitorMetrics {
    private final Db db;
    private final StockService stock;
    static final ZoneId ZONE=ZoneId.of("Asia/Shanghai");

    public MonitorMetrics(Db db,StockService stock) {this.db=db;this.stock=stock;}

    static class Bucket {
        public final String date;
        public int created;
        public int accepted;
        Bucket(LocalDate date){this.date=date.toString();}
    }

    static class Work {
        long id,repairSeconds;
        String deviceCode,no,status,area;
        Instant createdAt,resolvedAt,submittedAt,started,acceptedAt;
        boolean currentAccess,priceScope;
        int segments;
        void event(String action,Instant at){
            if("开始维修".equals(action)||"退回返修".equals(action))started=at;
            else if("提交完工".equals(action) && started!=null && !started.isAfter(at)){
                repairSeconds+=Duration.between(started,at).getSeconds();
                segments++;
                started=null;
            }
        }
    }

    private static BigDecimal minutes(long seconds,int divisor){
        return divisor==0?null:BigDecimal.valueOf(seconds).divide(BigDecimal.valueOf(60L*divisor),2,RoundingMode.HALF_UP);
    }

    private static MessageDigest newDigest(){
        try{return MessageDigest.getInstance("SHA-256");}
        catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }

    public Map<String,Object> report(String actor,String role,LocalDate from,LocalDate to,String area){
        return report(actor,role,from,to,area,200);
    }

    Map<String,Object> report(String actor,String role,LocalDate from,LocalDate to,String area,int detailLimit){
        if(to==null)to=LocalDate.now(ZONE);
        if(from==null)from=to.minusDays(6);
        require(!from.isAfter(to) && from.plusDays(92).isAfter(to),"请选择不超过 92 天的区间");
        Map<LocalDate,Bucket> buckets=new LinkedHashMap<>();
        for(LocalDate d=from;!d.isAfter(to);d=d.plusDays(1)) buckets.put(d,new Bucket(d));
        Timestamp start=Timestamp.from(from.atStartOfDay(ZONE).toInstant());
        Timestamp end=Timestamp.from(to.plusDays(1).atStartOfDay(ZONE).toInstant());
        // A device may have been managed in more than one area during the interval.
        // Count it once within the selected scope. The first later move closes the old location.
        int devices=db.jdbc.queryForObject("""
            select count(distinct d.code) from device d
            join staff s on s.site_code=d.site_code and s.enabled=true and s.username=?
            where d.enabled_on<=? and (
              ((s.area_scope='*' or s.area_scope=d.area) and (?='' or d.area=?)
               and not exists(select 1 from asset_relocation z where z.device_code=d.code and z.moved_at>=?))
              or exists(select 1 from asset_relocation r where r.device_code=d.code and r.moved_at>=?
                and (s.area_scope='*' or s.area_scope=r.from_area) and (?='' or r.from_area=?)
                and not exists(select 1 from asset_relocation p
                  where p.device_code=d.code and p.id<r.id and p.moved_at>=?)))
            """,Integer.class,actor,to,area,area,end,start,area,area,end);
        Map<Long,Work> records=new LinkedHashMap<>();
        db.jdbc.query("""
                select w.id,w.no,w.device_code,w.status,w.created_at,w.resolved_at,w.submitted_at,w.accepted_at,
                   e.action,e.created_at as happened,coalesce(o.area,d.area) as origin_area,
                   (s.area_scope='*' or s.area_scope=d.area) as current_access,
                   not exists(select 1 from stock_movement m where m.order_id=w.id
                     and (s.warehouse_scope<>'*' and s.warehouse_scope<>m.warehouse)) as price_scope
                from work_order w join device d on d.code=w.device_code
                left join asset_order_origin o on o.order_id=w.id
                left join order_event e on e.order_id=w.id and e.action in ('开始维修','退回返修','提交完工')
                join staff s on s.site_code=coalesce(o.site_code,d.site_code)
                  and (s.area_scope='*' or s.area_scope=coalesce(o.area,d.area))
                where s.username=? and s.enabled=true and (?='' or coalesce(o.area,d.area)=?) and d.enabled_on<=?
                and w.order_type='FAULT' and ((w.created_at>=? and w.created_at<?) or (w.resolved_at>=? and w.resolved_at<?))
                order by w.id,e.id
                """,rs->{
                    long id=rs.getLong("id");
                    var item=records.computeIfAbsent(id,k->new Work());
                    item.id=id;
                    item.no=rs.getString("no");
                    item.deviceCode=rs.getString("device_code");
                    item.status=rs.getString("status");
                    item.area=rs.getString("origin_area");
                    item.currentAccess=rs.getBoolean("current_access");
                    item.priceScope=rs.getBoolean("price_scope");
                    item.createdAt=rs.getTimestamp("created_at").toInstant();
                    var claimed=rs.getTimestamp("accepted_at");
                    item.acceptedAt=claimed==null?null:claimed.toInstant();
                    var resolution=rs.getTimestamp("resolved_at");
                    var submitted=rs.getTimestamp("submitted_at");
                    item.resolvedAt=resolution==null?null:resolution.toInstant();
                    item.submittedAt=submitted==null?null:submitted.toInstant();
                    if(rs.getString("action")!=null)item.event(rs.getString("action"),rs.getTimestamp("happened").toInstant());
                },actor,area,area,to,start,end,start,end);

        Set<String> failed=new HashSet<>();
        List<Map<String,Object>> details=new ArrayList<>();
        boolean showDetails=Set.of("CHIEF","QA","LEAD").contains(role);
        var digest=newDigest();
        boolean priced=showDetails && db.canPrice(actor) && !db.warehouses(actor).isEmpty();
        int created=0,accepted=0,timed=0,overdue=0,measured=0,visible=0;
        long repairSeconds=0,allSeconds=0;
        BigDecimal cost=BigDecimal.ZERO;
        int costs=0;
        for(var item:records.values()){
            var openDay=buckets.get(item.createdAt.atZone(ZONE).toLocalDate());
            var closeDay=item.resolvedAt==null?null:buckets.get(item.resolvedAt.atZone(ZONE).toLocalDate());
            if(openDay!=null){
                openDay.created++;created++;
                if(!Set.of("待审核","待补充","待复审").contains(item.status))failed.add(item.deviceCode);
            }
            Map<String,Object> detail=new LinkedHashMap<>();
            if(item.acceptedAt!=null)detail.put("response",minutes(Duration.between(item.createdAt,item.acceptedAt).getSeconds(),1));
            if(closeDay!=null){
                closeDay.accepted++;accepted++;
                long all=Duration.between(item.createdAt,item.resolvedAt).getSeconds();
                allSeconds+=all;
                detail.put("elapsed",minutes(all,1));
                if(item.segments>0){
                    timed++;repairSeconds+=item.repairSeconds;
                    detail.put("repair",minutes(item.repairSeconds,1));
                }
                if(item.submittedAt!=null){
                    long seconds=Duration.between(item.createdAt,item.submittedAt).getSeconds();
                    detail.put("sla",minutes(seconds,1));
                    detail.put("overdue",seconds>1800);
                    measured++;
                    if(seconds>1800)overdue++;
                }
                if(priced && item.priceScope && item.currentAccess){
                    var value=stock.cost(item.id);
                    if(Boolean.TRUE.equals(value.get("confirmed"))){
                        detail.put("material",value.get("material"));
                        detail.put("labor",value.get("labor"));
                        detail.put("total",value.get("total"));
                        cost=cost.add(new BigDecimal(value.get("total").toString()));costs++;
                    }
                }
            }
            if(showDetails && item.currentAccess){
                visible++;
                detail.put("id",item.id);detail.put("no",item.no);detail.put("deviceCode",item.deviceCode);
                detail.put("area",item.area);
                detail.put("status",item.status);detail.put("createdAt",item.createdAt);detail.put("resolvedAt",item.resolvedAt);
                digest.update(detail.toString().getBytes(StandardCharsets.UTF_8));
                if(visible<=detailLimit)details.add(detail);
            }
        }
        Map<String,Object> out=new LinkedHashMap<>();
        out.put("devices",devices);out.put("failed",failed.size());
        out.put("faultRate",devices==0?null:BigDecimal.valueOf(100L*failed.size()).divide(BigDecimal.valueOf(devices),2,RoundingMode.HALF_UP));
        out.put("created",created);out.put("accepted",accepted);out.put("timed",timed);
        out.put("measured",measured);out.put("overdue",overdue);
        out.put("from",from.toString());out.put("to",to.toString());out.put("area",area);
        out.put("repairMinutes",minutes(repairSeconds,timed));out.put("totalMinutes",minutes(allSeconds,accepted));
        if(priced){out.put("cost",cost);out.put("confirmed",costs);}
        if(showDetails){
            digest.update(out.toString().getBytes(StandardCharsets.UTF_8));
            for(var bucket:buckets.values()){
                digest.update((bucket.date+"/"+bucket.created+"/"+bucket.accepted).getBytes(StandardCharsets.UTF_8));
            }
            out.put("snapshot",HexFormat.of().formatHex(digest.digest()));
            out.put("details",details);out.put("detailCount",visible);
            out.put("areas",db.jdbc.queryForList("""
                select distinct r.from_area from asset_relocation r join staff s
                  on s.site_code=r.site_code and (s.area_scope='*' or s.area_scope=r.from_area)
                where s.username=? and s.enabled=true order by r.from_area
                """,String.class,actor));
        }
        out.put("trend",buckets.values());out.put("serverTime",Instant.now());
        return out;
    }
}
