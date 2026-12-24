package cn.opsbridge;

import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;

import static cn.opsbridge.Db.*;
import static cn.opsbridge.StockAccounting.*;

@RestController
@RequestMapping("/api/v1")
class StockApi {
    final Db db;
    final StockAccounting accounting;
    final StockService service;
    final ObjectMapper json;

    StockApi(Db db,StockAccounting accounting,StockService service,ObjectMapper json){
        this.db=db;this.accounting=accounting;this.service=service;this.json=json;
    }

    private String role(String actor){
        return db.one("select role_code from staff where enabled=true and username=?",actor).get("role_code").toString();
    }

    @GetMapping("/work-orders/{id}/cost")
    @Transactional(readOnly=true)
    Object cost(Authentication a,@PathVariable long id){
        String actor=a.getName();
        allow(db.canPrice(actor) && !db.warehouses(actor).isEmpty() && role(actor).equals("CHIEF"));
        var row=db.one("select device_code from work_order where id=?",id);
        allow(db.allowed(actor,(String)row.get("device_code")));
        return service.cost(id);
    }

    @GetMapping("/materials")
    @Transactional
    Object materials(Authentication auth,@RequestParam(defaultValue="30") int days){
        String actor=auth.getName(),role=role(actor);
        allow(Set.of("CHIEF","STORE","TECH").contains(role));
        require(days>=1 && days<=366,"统计周期 1 至 366 天");
        boolean price=db.canPrice(actor), tech=role.equals("TECH"), store=role.equals("STORE");
        List<String> warehouses=db.warehouses(actor);
        allow(!warehouses.isEmpty());
        var result=new LinkedHashMap<String,Object>();
        result.put("warehouses",warehouses);
        result.put("price",price);
        if(!warehouses.isEmpty()){
            accounting.ensureVisibleBooks();
            orderData(result,actor,tech,store,price);
            if(price && warehouses.contains(MAIN))result.put("suppliers",db.rows("""
                select id,name,part_code as partCode,quote,lead_days as leadDays,enabled
                from stock_supplier order by part_code,name
                """));
        }
        if(!tech)inventoryData(result,actor,warehouses,price,days);
        return result;
    }

    private void orderData(Map<String,Object> result,String actor,boolean tech,boolean store,boolean price){
        String assigned=tech?" and w.assignee=s.username":"";
        String scope="""
            join device d on d.code=w.device_code join staff s
             on s.site_code=d.site_code and (s.area_scope='*' or s.area_scope=d.area)
            where s.username=?
            """+assigned;
        String amount=price?",-m.amount as issueAmount,round(m.amount/m.delta,6) as unitCost":"";
        String warehouseFilter=" and m.warehouse in ('"+String.join("','",db.warehouses(actor))+"')";
        var issues=db.rows("""
            select m.id,m.warehouse,m.voucher,m.part_code as partCode,m.bin,-m.delta as qty,w.no,w.status,
             -m.delta-(select coalesce(sum(r.qty),0) from stock_return r where r.issue_line_id=m.id) as available
            """+amount+" from stock_movement m join work_order w on w.id=m.order_id "+scope+warehouseFilter+" and m.kind='出库' order by m.id desc",actor);
        result.put("issues",issues);
        result.put("returns",db.rows("""
            select r.id,m.warehouse,r.qty,r.voucher,r.applicant,r.receiver,m.part_code as partCode,m.bin,
                   m.voucher as issueNo,w.no
            """+(price?",round(m.amount/m.delta,6) as unitCost,(select amount from stock_movement sm where sm.voucher=r.voucher and sm.kind='退料') as amount":"")+"""
             from stock_return r join stock_movement m on r.issue_line_id=m.id
             join work_order w on w.id=m.order_id
            """+scope+warehouseFilter+" order by r.id desc",actor));
        if(store)return;
        var orders=db.rows("""
            select w.id,w.no,w.device_code as deviceCode,w.order_type as orderType,w.status,
                  l.id as laborId,l.hours,l.reviewer
            """+(price?",l.rate":"")+" from work_order w left join labor_entry l on l.order_id=w.id "+scope+
            " and w.status in ('维修中','待验收','已验收') order by w.id desc",actor);
        var totals=new TreeMap<String,BigDecimal>();
        if(price){
            for(var row:orders){
                var c=service.cost(asLong(row.get("id")));
                row.putAll(c);
                if(Boolean.TRUE.equals(c.get("confirmed"))){
                    String type="MAINT".equals(row.get("orderType"))?"保养":"维修";
                    totals.merge(row.get("deviceCode")+" · "+type,(BigDecimal)c.get("total"),BigDecimal::add);
                }
            }
        }
        result.put("orders",orders);
        result.put("totals",totals);
    }

    private void inventoryData(Map<String,Object> out,String actor,List<String> warehouses,boolean price,int days){
        var balances=new ArrayList<Map<String,Object>>();
        var takes=new ArrayList<Map<String,Object>>();
        var movements=new ArrayList<Map<String,Object>>();
        var zone=ZoneId.of("Asia/Shanghai");
        var date=LocalDate.now(zone);
        var since=Timestamp.from(date.minusDays(days-1L).atStartOfDay(zone).toInstant());
        var prior=Timestamp.from(date.minusDays(2L*days-1).atStartOfDay(zone).toInstant());
        var until=Timestamp.from(date.plusDays(1).atStartOfDay(zone).toInstant());
        for(String wh:warehouses){
            takes.addAll(db.rows("""
                select id,warehouse,part_code as partCode,bin,expected,actual,actor,status,reviewer,note,voucher
                from stock_take where warehouse=? order by id desc
                """,wh));
            movements.addAll(db.rows("""
                select m.id,m.warehouse,m.voucher,m.part_code as partCode,m.bin,m.delta,m.kind,m.created_at as createdAt
                """+(price?",m.amount,s.name as supplier,round(m.amount/nullif(m.delta,0),6) as unitPrice":"")+"""
                 from stock_movement m left join stock_supplier s on m.supplier_id=s.id
                 where m.warehouse=? order by m.id desc limit 200
                """,wh));
            // Consumption and valuation are warehouse-wide, not repeated bin-level stock.
            var rows=db.rows("""
                select b.warehouse,b.part_code as partCode,b.qty,b.amount,
                  (select coalesce(-sum(m.delta),0) from stock_movement m
                   where m.warehouse=b.warehouse and m.part_code=b.part_code and m.kind in ('出库','退料')
                     and m.created_at>=? and m.created_at<?) as usedQty,
                  (select coalesce(-sum(m.delta),0) from stock_movement m
                   where m.warehouse=b.warehouse and m.part_code=b.part_code and m.kind in ('出库','退料')
                     and m.created_at>=? and m.created_at<?) as priorQty,
                  (select min(lead_days) from stock_supplier v where v.part_code=b.part_code and v.enabled=true) as leadDays,
                  (select coalesce(sum(threshold),0) from
                """+table(wh)+" x where x.part_code=b.part_code) as safety from stock_book b where b.warehouse=? order by b.part_code",
                since,until,prior,since,wh);
            for(var row:rows){
                long qty=asLong(row.get("qty")),used=asLong(row.get("usedQty")),safety=asLong(row.get("safety"));
                if(!price)row.remove("amount");
                else if(qty>0)row.put("average",((BigDecimal)row.get("amount")).divide(BigDecimal.valueOf(qty),6,RoundingMode.HALF_UP));
                if(row.get("leadDays")!=null && db.warehouse(actor,MAIN)){
                    long lead=asLong(row.get("leadDays"));
                    long forecast=BigDecimal.valueOf(Math.max(0,used)).multiply(BigDecimal.valueOf(lead))
                        .divide(BigDecimal.valueOf(days),0,RoundingMode.CEILING).longValueExact();
                    row.put("suggested",Math.max(0,forecast+safety-qty));
                }else row.remove("leadDays");
                row.put("bins",db.rows("select bin,qty,threshold from "+table(wh)+" where part_code=? order by bin",row.get("partCode")));
                balances.add(row);
            }
        }
        out.put("balances",balances);out.put("takes",takes);out.put("movements",movements);
    }

    @PostMapping({"/material-returns","/material-returns/{id}/receive","/labor-entries","/labor-entries/{id}/review",
                  "/transfers","/stocktakes","/stocktakes/{id}/count","/stocktakes/{id}/review","/stocktakes/{id}/cancel",
                  "/suppliers","/stock-thresholds"})
    @Transactional
    Map<String,String> command(Authentication auth,HttpServletRequest request,
            @PathVariable(required=false) Long id,@RequestHeader("Idempotency-Key") String key,
            @RequestBody Map<String,Object> data) throws Exception {
        String actor=auth.getName(),role=role(actor),path=request.getRequestURI();
        String resource=path.split("/")[3],action=path.substring(path.lastIndexOf('/')+1);
        allow(switch(resource){
            case "material-returns" -> role.equals(id==null?"TECH":"STORE") && !db.warehouses(actor).isEmpty();
            case "labor-entries" -> role.equals(id==null?"TECH":"CHIEF") && !db.warehouses(actor).isEmpty() && (id==null || db.canPrice(actor));
            case "transfers" -> role.equals("STORE") && db.warehouse(actor,MAIN) && db.warehouse(actor,AUX);
            case "stocktakes" -> switch(action){
                case "review" -> role.equals("CHIEF");
                case "cancel" -> Set.of("CHIEF","STORE").contains(role);
                default -> role.equals("STORE");
            };
            case "suppliers" -> role.equals("STORE") && db.canPrice(actor) && db.warehouse(actor,MAIN);
            case "stock-thresholds" -> role.equals("STORE") && db.warehouse(actor,text(data,"warehouse"));
            default -> false;
        });
        if(resource.equals("stocktakes")){
            String wh=id==null?text(data,"warehouse"):db.one("select warehouse from stock_take where id=?",id).get("warehouse").toString();
            allow(db.warehouse(actor,wh));
        }
        if(resource.equals("material-returns") || resource.equals("labor-entries")){
            String scope=resource.equals("material-returns")?
                (id==null?"select order_id from stock_movement where id=? and kind='出库'":
                "select m.order_id from stock_return r join stock_movement m on m.id=r.issue_line_id where r.id=?"):
                (id==null?"select id as order_id from work_order where id=?":"select order_id from labor_entry where id=?");
            long ref=id==null?positive(data,resource.equals("material-returns")?"issueLineId":"orderId"):id;
            if(resource.equals("material-returns")){
                String sql=id==null?"select warehouse from stock_movement where id=? and kind='出库'":"select m.warehouse from stock_movement m join stock_return r on m.id=r.issue_line_id where r.id=?";
                allow(db.warehouse(actor,(String)db.one(sql,ref).get("warehouse")));
            }
            var order=db.one("select device_code,assignee from work_order where id=("+scope+")",ref);
            allow(db.allowed(actor,order.get("device_code").toString()) && (id!=null || actor.equals(order.get("assignee"))));
        }
        require(key.matches("[a-zA-Z0-9_.:-]{1,80}"),"操作标识无效");
        String content=path+"\n"+json.writeValueAsString(new TreeMap<>(data));
        String digest=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8)));
        db.run("insert into operation_log(actor,op_key,signature,route,request_id) values(?,?,?,?,?) on duplicate key update op_key=op_key",
            actor,key,digest,path,request.getAttribute("requestId"));
        var prev=db.one("select signature,result_text from operation_log where actor=? and op_key=? for update",actor,key);
        require(digest.equals(prev.get("signature")),"操作内容与原记录不符");
        if(prev.get("result_text")!=null)return Map.of("result",prev.get("result_text").toString());
        String result=switch(resource){
            case "material-returns" -> id==null?service.requestReturn(actor,data):service.receive(actor,id);
            case "labor-entries" -> id==null?service.labor(actor,data):service.reviewLabor(actor,id,data);
            case "stocktakes" -> id==null?service.startTake(actor,data):service.take(actor,role,action,id,data);
            case "transfers" -> service.transfer(actor,data);
            case "suppliers" -> service.supplier(actor,data);
            case "stock-thresholds" -> service.threshold(actor,data);
            default -> throw new IllegalArgumentException("无效请求");
        };
        db.run("update operation_log set result_text=? where actor=? and op_key=?",result,actor,key);
        return Map.of("result",result);
    }
}
