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
    OperationsApi(Db db,WorkOrders orders,Inventory inventory,ObjectMapper json,DeviceMapper devices){
        this.db=db;this.orders=orders;this.inventory=inventory;this.json=json;this.devices=devices;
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
        out.put("users",db.rows("select username,name,role_code as `role`,enabled,department from staff order by username"));
        out.put("devices",devices.selectList(null).stream().sorted(Comparator.comparing(d->d.code)).toList());
        out.put("categories",db.rows("select * from category order by name"));
        out.put("tasks",db.rows("select id,device_code as deviceCode,assignee,period,status,remark from inspection_task where ?=1 or assignee=? order by id desc",manager?1:0,actor));
        String visibility=switch(role){
            case "TECH" -> "w.assignee=?";
            case "PATROL" -> "w.reporter=?";
            case "STORE" -> "? is not null and exists(select 1 from picking p where p.order_id=w.id)";
            case "CHIEF","QA" -> "? is not null";
            default -> "? is null";
        };
        out.put("orders",db.rows("select w.id,w.no,w.device_code as deviceCode,w.description,w.category,w.status,w.reporter,w.assignee,w.version,w.created_at as createdAt from work_order w where "+visibility+" order by w.id desc",actor));
        out.put("events",db.rows("select e.order_id as orderId,e.actor,e.action,e.note,e.created_at as createdAt from order_event e join work_order w on w.id=e.order_id where "+visibility+" order by e.id",actor));
        boolean materials=!role.equals("PATROL");
        out.put("parts",materials?db.rows("select * from part order by code"):List.of());
        out.put("stock",materials?db.rows("select part_code as partCode,bin,qty,threshold from stock order by part_code,bin"):List.of());
        boolean prices=role.equals("STORE")||manager||admin;
        out.put("ledger",prices?db.rows("select voucher,part_code as partCode,bin,delta,price,kind,actor,created_at as createdAt from stock_ledger order by id desc"):List.of());
        var picks=db.rows("select p.id,p.order_id as orderId,p.status,p.issue_no as issueNo from picking p join work_order w on w.id=p.order_id where "+visibility+" order by p.id desc",actor);
        var items=db.rows("select i.picking_id as pickingId,i.part_code as partCode,i.bin,i.qty from picking_item i join picking p on p.id=i.picking_id join work_order w on w.id=p.order_id where "+visibility+" order by i.part_code,i.bin",actor)
            .stream().collect(java.util.stream.Collectors.groupingBy(i->i.get("pickingId")));
        for(var p:picks){
            var lines=items.get(p.get("id"));
            p.putAll(lines.getFirst());
            p.put("items",lines);
        }
        out.put("pickings",picks);
        out.put("inbox",db.rows("select id,title,order_id as orderId,done,seen,created_at as createdAt from inbox where username=? order by id desc",actor));
        out.put("audit",admin?db.rows("select actor,request_id as requestId,route,status,created_at as createdAt from audit_log order by id desc limit 100"):List.of());
        return out;
    }

    @GetMapping("/inbox")
    Object inbox(Authentication a){return db.rows("select id,title,order_id as orderId,seen,done from inbox where username=? order by id desc",a.getName());}

    @GetMapping("/pickings/{id}/issue-result")
    Object result(Authentication a,@PathVariable long id){
        allow(Set.of("CHIEF","STORE").contains(role(a.getName())));
        var p=db.one("select status,issue_no from picking where id=?",id);
        if(p.get("issue_no")!=null)return Map.of("resultState","ISSUED","issueNo",p.get("issue_no"));
        return Map.of("resultState",Set.of("已撤回","已驳回").contains(p.get("status"))?"NOT_ISSUED":"UNRESOLVED");
    }

    @PostMapping({"/inspection-tasks","/inspection-tasks/{id}/results","/work-orders","/work-orders/{id}/actions",
        "/pickings","/pickings/{id}/actions","/receipts","/inbox/{id}/read","/categories","/users/{id}"})
    @Transactional
    Map<String,String> write(Authentication a,HttpServletRequest req,@RequestBody Map<String,Object> input,
            @RequestHeader("Idempotency-Key") String key,@PathVariable(required=false) String id) throws Exception {
        String actor=a.getName(),role=role(actor),route=req.getRequestURI();
        require(key.matches("[a-zA-Z0-9_.:-]{1,80}"),"操作标识无效");
        String canonical=route+"\n"+json.writeValueAsString(new TreeMap<>(input));
        String signature=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
        db.run("insert into operation_log(actor,op_key,signature,route,request_id) values(?,?,?,?,?) on duplicate key update op_key=op_key",
            actor,key,signature,route,req.getAttribute("requestId"));
        var prior=db.one("select signature,result_text from operation_log where actor=? and op_key=? for update",actor,key);
        require(signature.equals(prior.get("signature")),"操作标识已用于不同内容，请核对原单");
        if(prior.get("result_text")!=null)return Map.of("result",prior.get("result_text").toString());
        String result=switch(route.split("/")[3]){
            case "inspection-tasks" -> id==null?orders.schedule(role,input):orders.inspect(actor,role,Long.parseLong(id),input);
            case "work-orders" -> id==null?orders.report(actor,role,input,null):orders.advance(actor,role,Long.parseLong(id),input);
            case "pickings" -> id==null?inventory.apply(actor,role,input):inventory.handle(actor,role,Long.parseLong(id),input);
            case "receipts" -> inventory.receipt(actor,role,input);
            case "categories" -> {
                allow(role.equals("ADMIN"));
                String name=text(input,"name");
                require(name.length()<=50 && input.get("enabled") instanceof Boolean,"分类无效");
                db.run("insert into category values(?,?) on duplicate key update enabled=?",name,input.get("enabled"),input.get("enabled"));
                yield name;
            }
            case "users" -> {
                allow(role.equals("ADMIN") && !actor.equalsIgnoreCase(id));
                require(input.get("enabled") instanceof Boolean,"请选择账号状态");
                require(db.jdbc.update("update staff set enabled=?,auth_version=auth_version+1 where username=? and role_code<>'ADMIN'",input.get("enabled"),id)==1,"不能更改此账号");
                yield id;
            }
            case "inbox" -> {
                db.one("select id from inbox where id=? and username=?",Long.parseLong(id),actor);
                db.run("update inbox set seen=true where id=? and username=?",Long.parseLong(id),actor);
                yield id;
            }
            default -> throw new IllegalArgumentException("未知操作");
        };
        db.run("update operation_log set result_text=? where actor=? and op_key=?",result,actor,key);
        return Map.of("result",result);
    }
}
