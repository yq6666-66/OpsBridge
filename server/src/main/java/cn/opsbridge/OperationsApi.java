package cn.opsbridge;

import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;
import static cn.opsbridge.Db.*;

@RestController
@RequestMapping("/api/v1")
class OperationsApi {
    final Db db;
    final WorkOrders orders;
    final Inventory inventory;
    final ObjectMapper json;
    final DeviceMapper devices;
    final CatalogCache categories;
    final org.springframework.transaction.support.TransactionTemplate tx;
    OperationsApi(Db db,WorkOrders orders,Inventory inventory,ObjectMapper json,DeviceMapper devices,CatalogCache categories,org.springframework.transaction.PlatformTransactionManager tm){
        tx=new org.springframework.transaction.support.TransactionTemplate(tm);
        this.db=db;this.orders=orders;this.inventory=inventory;this.json=json;this.devices=devices;this.categories=categories;
    }

    private String role(String user){
        return (String)db.one("select role_code from staff where enabled=true and username=?",user).get("role_code");
    }

    @GetMapping("/workspace")
    @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    Map<String,Object> workspace(Authentication a){
        String actor=a.getName(),role=role(actor);
        boolean manager=role.equals("CHIEF"),admin=role.equals("ADMIN");
        var out=new LinkedHashMap<String,Object>();
        var scope=db.one("select site_code as site,area_scope as area,extra_site as extra from staff where username=?",actor);
        out.put("scope",scope);
        out.put("users",role.equals("SUMMARY")?List.of():db.rows("select username,name,role_code as `role`,enabled,department"+(admin?",site_code as site,area_scope as area,extra_site as extra,warehouse_scope as warehouse,price_access as price,import_until as importUntil":"")+" from staff where ?=1 or site_code=? order by username",admin?1:0,scope.get("site")));
        out.put("devices",role.equals("SUMMARY")?List.of():devices.selectList(new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<DeviceMapper.Device>()
          .eq("site_code",scope.get("site")).eq(!"*".equals(scope.get("area")),"area",scope.get("area")).orderByAsc("code")));
        out.put("categories",role.equals("SUMMARY")?List.of():categories.categories());
        out.put("tasks",db.rows("select id,device_code as deviceCode,assignee,period,status,remark from inspection_task where (?=1 or assignee=?) and device_code in (select d.code from device d join staff s on s.site_code=d.site_code and (s.area_scope='*' or s.area_scope=d.area) where s.username=?) order by id desc",manager?1:0,actor,actor));
        var warehouses=db.warehouses(actor);
        String whSql=warehouses.isEmpty()?"('NONE')":"('"+String.join("','",warehouses)+"')";
        String visibility=switch(role){
            case "TECH" -> "exists (select 1 from staff u where u.username=? and (w.assignee=u.username or exists(select 1 from order_helper h where h.order_id=w.id and h.helper=u.username and h.state='待协作')))";
            case "PATROL" -> "w.reporter=?";
            case "STORE" -> "? is not null and exists(select 1 from picking p where p.order_id=w.id and p.warehouse in "+whSql+")";
            case "CHIEF","QA","LEAD" -> "? is not null";
            default -> "? is null";
        };
        visibility="("+visibility+") and exists(select 1 from device d join staff s on d.site_code=s.site_code and (s.area_scope='*' or s.area_scope=d.area) where d.code=w.device_code and s.username=?)";
        out.put("orders",db.rows("select w.priority,w.order_type as orderType,w.review_round as reviewRound,w.first_reviewer as reviewer,"+
          (manager||role.equals("LEAD")||role.equals("PATROL")?"w.estimate,":"")+"w.id,w.no,w.device_code as deviceCode,w.description,w.category,w.status,w.reporter,w.assignee,w.version,w.created_at as createdAt from work_order w where "+visibility+" order by w.id desc",actor,actor));
        out.put("events",db.rows("select e.order_id as orderId,e.actor,e.action,e.note,e.created_at as createdAt from order_event e join work_order w on w.id=e.order_id where "+visibility+" order by e.id",actor,actor));
        boolean materials=!warehouses.isEmpty() && Set.of("TECH","CHIEF","STORE","ADMIN").contains(role);
        out.put("parts",materials?db.rows("select * from part order by code"):List.of());
        var bins=new ArrayList<Map<String,Object>>();
        if(materials)for(String wh:warehouses)bins.addAll(db.rows("select ? as warehouse,part_code as partCode,bin,qty,threshold from "+StockAccounting.table(wh)+" order by part_code,bin",wh));
        out.put("warehouses",materials?warehouses:List.of());
        out.put("stock",bins);
        boolean prices=materials && db.canPrice(actor);
        out.put("priceAccess",prices);
        out.put("ledger",prices?db.rows("select warehouse,voucher,part_code as partCode,bin,delta,round(amount/nullif(delta,0),2) as price,kind,actor,created_at as createdAt from stock_movement where warehouse in "+whSql+" order by id desc"):List.of());
        var picks=!materials?new ArrayList<Map<String,Object>>():db.rows("select p.id,p.warehouse,p.order_id as orderId,p.status,p.issue_no as issueNo from picking p join work_order w on w.id=p.order_id where p.warehouse in "+whSql+" and "+visibility+" order by p.id desc",actor,actor);
        var items=db.rows("select i.picking_id as pickingId,i.part_code as partCode,i.bin,i.qty from picking_line i join picking p on p.id=i.picking_id join work_order w on w.id=p.order_id where p.warehouse in "+whSql+" and "+visibility+" order by i.part_code,i.bin",actor,actor)
            .stream().collect(java.util.stream.Collectors.groupingBy(i->i.get("pickingId")));
        for(var p:picks){
            var lines=items.get(p.get("id"));
            p.putAll(lines.getFirst());
            p.put("items",lines);
        }
        out.put("pickings",picks);
        out.put("inbox",inbox(a));
        out.put("audit",admin?db.rows("select actor,request_id as requestId,route,status,created_at as createdAt from audit_log order by id desc limit 100"):List.of());
        return out;
    }

    private static final String VISIBLE_INBOX="""
            from inbox i where i.username=? and i.archived=false
            and (ref not like 'LOWWH%' or exists(select 1 from staff sx where sx.username=i.username
              and sx.enabled=true and sx.role_code in ('STORE','CHIEF')
              and (sx.warehouse_scope='*' or sx.warehouse_scope=substring(i.ref,4,4))
              and ((sx.site_code='MAIN' and substring(i.ref,4,4) in ('WH01','WH02')) or (sx.site_code='EAST' and substring(i.ref,4,4)='WH03'))))
            and (device_code is null and order_id is null and ref not like 'TASK%' or exists(
              select 1 from device d join staff s on d.site_code=s.site_code and (s.area_scope='*' or s.area_scope=d.area)
              where s.username=i.username and d.code=coalesce(i.device_code,(select w.device_code from work_order w where w.id=i.order_id))))
            """;
    @GetMapping("/inbox")
    Object inbox(Authentication a){
        return db.rows("select id,title,order_id as orderId,seen,done,created_at as createdAt "
                +VISIBLE_INBOX+" order by id desc",a.getName());
    }

    @GetMapping("/pickings/{id}/issue-result")
    Object result(Authentication a,@PathVariable long id,@RequestHeader(value="Idempotency-Key",required=false) String key){
        allow(Set.of("CHIEF","STORE").contains(role(a.getName())));
        var p=db.one("select p.warehouse,p.status,p.issue_no,w.device_code from picking p join work_order w on w.id=p.order_id where p.id=?",id);
        allow(db.warehouse(a.getName(),(String)p.get("warehouse")) && db.allowed(a.getName(),(String)p.get("device_code")));
        if(p.get("issue_no")!=null)return Map.of("resultState","ISSUED","issueNo",p.get("issue_no"));
        if(key!=null&&!db.rows("select 1 from issue_attempt where actor=? and op_key=? and picking_id=? and state='ROLLED_BACK'",a.getName(),key,id).isEmpty())return Map.of("resultState","NOT_ISSUED");
        return Map.of("resultState",Set.of("已撤回","已驳回").contains(p.get("status"))?"NOT_ISSUED":"UNRESOLVED");
    }

    @PostMapping({"/inspection-tasks","/inspection-tasks/{id}/results","/work-orders","/work-orders/{id}/actions",
        "/pickings","/pickings/{id}/actions","/receipts","/inbox/{id}/read","/categories","/users/{id}"})
    Map<String,String> write(Authentication a,HttpServletRequest req,@RequestBody Map<String,Object> input,
            @RequestHeader("Idempotency-Key") String key,@PathVariable(required=false) String id) throws Exception {
        String actor=a.getName(),route=req.getRequestURI();
        String role=role(actor);
        boolean issue=route.startsWith("/api/v1/pickings/") && "出库".equals(input.get("action")) && role.equals("STORE");
        if(issue)allow(db.warehouse(actor,(String)db.one("select warehouse from picking where id=?",Long.parseLong(id)).get("warehouse")));

        require(key.matches("[a-zA-Z0-9_.:-]{1,80}"),"操作标识无效");
        String canonical=route+"\n"+json.writeValueAsString(new TreeMap<>(input));
        String signature=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
        try{
          return tx.execute(status->{
        String device=switch(route.split("/")[3]){
            case "inspection-tasks" -> id==null?text(input,"deviceCode"):(String)db.one("select device_code from inspection_task where id=?",Long.parseLong(id)).get("device_code");
            case "work-orders" -> id==null?text(input,"deviceCode"):(String)db.one("select device_code from work_order where id=?",Long.parseLong(id)).get("device_code");
            case "pickings" -> {
                String wh=id==null?(input.containsKey("warehouse")?text(input,"warehouse"):"WH01"):(String)db.one("select warehouse from picking where id=?",Long.parseLong(id)).get("warehouse");
                allow(db.warehouse(actor,wh));
                allow(switch(id==null?"申请":text(input,"action")){
                    case "申请","撤回" -> role.equals("TECH");
                    case "批准","驳回" -> role.equals("CHIEF");
                    case "出库" -> role.equals("STORE");
                    default -> false;
                });
                yield (String)(id==null?db.one("select device_code from work_order where id=?",positive(input,"orderId")):db.one("select w.device_code from picking p join work_order w on w.id=p.order_id where p.id=?",Long.parseLong(id))).get("device_code");
            }
            case "inbox" -> {
                // Lock the current scope before looking up either a new read or its prior receipt.
                db.one("select username from staff where username=? and enabled=true for update",actor);
                allow(!db.rows("select i.id "+VISIBLE_INBOX+" and i.id=?",actor,Long.parseLong(id)).isEmpty());
                yield null;
            }
            case "receipts" -> {allow(role.equals("STORE") && db.warehouse(actor,input.containsKey("warehouse")?text(input,"warehouse"):"WH01"));yield null;}
            default -> null;
        };
        if(device!=null)allow(db.allowed(actor,device));
        db.run("insert into operation_log(actor,op_key,signature,route,request_id,original_role) values(?,?,?,?,?,?) on duplicate key update op_key=op_key",
            actor,key,signature,route,req.getAttribute("requestId"),role);
        var prior=db.one("select signature,result_text,original_role from operation_log where actor=? and op_key=? for update",actor,key);
        require(signature.equals(prior.get("signature")),"操作标识已用于不同内容，请核对原单");
        allow(role.equals(prior.get("original_role")));
        if(prior.get("result_text")!=null)return Map.of("result",prior.get("result_text").toString());
        if(issue)require(db.rows("select 1 from issue_attempt where actor=? and op_key=?",actor,key).isEmpty(),"原操作已回滚，请使用新操作标识");
        String result=switch(route.split("/")[3]){
            case "inspection-tasks" -> id==null?orders.schedule(role,input):orders.inspect(actor,role,Long.parseLong(id),input);
            case "work-orders" -> id==null?orders.report(actor,role,input,null):orders.advance(actor,role,Long.parseLong(id),input);
            case "pickings" -> id==null?inventory.apply(actor,role,input):inventory.handle(actor,role,Long.parseLong(id),input);
            case "receipts" -> inventory.receipt(actor,role,input);
            case "categories" -> {
                allow(role.equals("ADMIN"));
                String name=text(input,"name");
                require(name.length()<=50 && input.get("enabled") instanceof Boolean,"分类无效");
                var before=db.rows("select enabled from category where name=?",name);
                db.run("insert into config_revision(kind,subject,before_value,after_value,actor,request_id) values('故障分类',?,?,?,?,?)",name,before.toString(),input.get("enabled").toString(),actor,req.getAttribute("requestId"));
                db.run("insert into category values(?,?) on duplicate key update enabled=?",name,input.get("enabled"),input.get("enabled"));
                yield name;
            }
            case "users" -> {
                allow(role.equals("ADMIN") && !actor.equalsIgnoreCase(id));
                require(input.get("enabled") instanceof Boolean,"请选择账号状态");
                var previous=db.one("select enabled,import_until from staff where username=? and role_code<>'ADMIN' for update",id);
                require(db.jdbc.update("update staff set enabled=?,import_until=null,auth_version=auth_version+1 where username=? and role_code<>'ADMIN'",input.get("enabled"),id)==1,"不能更改此账号");
                db.run("insert into config_revision(kind,subject,before_value,after_value,actor,request_id) values('账号启停',?,?,?,?,?)",
                    id,previous.toString(),Boolean.TRUE.equals(input.get("enabled"))?"已启用，临时授权已清空":"已停用，临时授权已清空",actor,req.getAttribute("requestId"));
                yield id;
            }
            case "inbox" -> {
                db.run("update inbox set seen=true where id=? and username=?",Long.parseLong(id),actor);
                yield id;
            }
            default -> throw new IllegalArgumentException("未知操作");
        };
        db.run("update operation_log set result_text=? where actor=? and op_key=?",result,actor,key);
        return Map.of("result",result);
          });
        }catch(org.springframework.web.server.ResponseStatusException failure){
            if(issue && failure.getStatusCode().value()==409 && failure.getReason()!=null && failure.getReason().startsWith("库存不足"))
                db.run("insert into issue_attempt(actor,op_key,picking_id,state,request_id) values(?,?,?,'ROLLED_BACK',?) on duplicate key update state=state",actor,key,Long.parseLong(id),req.getAttribute("requestId"));
            throw failure;
        }
    }
}
