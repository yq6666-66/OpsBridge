package cn.opsbridge;

import java.math.BigDecimal;
import java.util.*;
import org.springframework.stereotype.Service;
import static cn.opsbridge.Db.*;
import static cn.opsbridge.StockAccounting.*;

@Service
class Inventory {
    final Db db;
    final WorkOrders orders;
    final StockAccounting accounts;
    Inventory(Db db,WorkOrders orders,StockAccounting accounts){
        this.db=db;this.orders=orders;this.accounts=accounts;
    }

    String receipt(String actor,String role,Map<String,Object> data){
        String wh=data.containsKey("warehouse")?text(data,"warehouse"):MAIN;
        table(wh);
        allow(role.equals("STORE") && db.warehouse(actor,wh));
        String part=text(data,"partCode"),bin=bin(text(data,"bin"));
        int qty=positive(data,"qty");
        BigDecimal price=money(data.get("price"));
        accounts.lock(part);
        Long supplier=null;
        if(data.containsKey("supplierId")){
            supplier=(long)positive(data,"supplierId");
            db.one("select id from stock_supplier where id=? and part_code=? and enabled=true for update",supplier,part);
        }
        String voucher=voucher("RK");
        accounts.post(actor,wh,part,bin,qty,price.multiply(BigDecimal.valueOf(qty)),voucher,"入库",null,supplier);
        return voucher;
    }

    String apply(String actor,String role,Map<String,Object> data){
        String wh=data.containsKey("warehouse")?text(data,"warehouse"):MAIN;
        int id=positive(data,"orderId");
        var order=db.one("select * from work_order where id=? for update",id);
        allow(role.equals("TECH") && actor.equals(order.get("assignee")) &&
              db.allowed(actor,(String)order.get("device_code")) && db.warehouse(actor,wh));
        require(order.get("status").equals("维修中"),"仅维修中可领料");
        var items=data.getOrDefault("items",List.of(data));
        if(!(items instanceof List<?> lines) || lines.isEmpty() || lines.size()>50)throw new IllegalArgumentException("请选择 1 至 50 条明细");
        long pick=db.insert("insert into picking(order_id,applicant,warehouse) values(?,?,?)",id,actor,wh);
        for(var row:lines){
            if(!(row instanceof Map<?,?> fields))throw new IllegalArgumentException("请检查领料明细");
            @SuppressWarnings("unchecked") var line=(Map<String,?>)fields;
            String part=text(line,"partCode"),bin=text(line,"bin");
            db.one("select qty from "+table(wh)+" where part_code=? and bin=?",part,bin);
            db.run("insert into picking_line values(?,?,?,?)",pick,part,bin,positive(line,"qty"));
        }
        orders.log(id,actor,"申请领料","领料单 #"+pick);
        db.notify(db.materialsReceiver("CHIEF",actor,(String)order.get("device_code"),wh),"领料待审批 · "+order.get("no"),(long)id,"PK"+pick);
        return Long.toString(pick);
    }

    String handle(String actor,String role,long id,Map<String,Object> data){
        String action=text(data,"action");
        long oid=((Number)db.one("select order_id from picking where id=?",id).get("order_id")).longValue();
        var order=db.one("select * from work_order where id=? for update",oid);
        var pick=db.one("select * from picking where id=? for update",id);
        String wh=(String)pick.get("warehouse");
        allow(db.allowed(actor,(String)order.get("device_code")) && db.warehouse(actor,wh));
        String state=(String)pick.get("status"),next,issue=null;
        switch(action){
            case "撤回" -> {
                allow(role.equals("TECH") && actor.equals(pick.get("applicant")));
                require(List.of("待审批","待出库").contains(state),"已办结，不可撤回");
                next="已撤回";
            }
            case "批准","驳回" -> {
                allow(role.equals("CHIEF") && !actor.equals(pick.get("applicant")));
                require(state.equals("待审批"),"审批状态已更改");
                next=action.equals("批准")?"待出库":"已驳回";
            }
            case "出库" -> {
                allow(role.equals("STORE"));
                require(data.keySet().stream().allMatch(Set.of("action","note")::contains),"请使用原批准明细出库");
                if(state.equals("已出库"))return (String)pick.get("issue_no");
                require(state.equals("待出库") && order.get("status").equals("维修中"),"当前无法出库");
                next="已出库";issue=issue(actor,id,oid,wh);
            }
            default -> throw new IllegalArgumentException("未知领料操作");
        }
        db.run("update picking set status=?,issue_no=? where id=?",next,issue,id);
        db.finish("PK"+id);
        if(next.equals("待出库")) db.notify(db.materialsReceiver("STORE",actor,(String)order.get("device_code"),wh),"待出库 · "+order.get("no"),oid,"PK"+id);
        orders.log(oid,actor,"领料"+action,"领料单 #"+id+(issue==null?"":" · "+issue));
        return issue==null?next:issue;
    }

    // The parent order and picking are already locked. Lock balances in a stable order.
    private String issue(String actor,long id,long oid,String wh){
        String voucher=voucher("CK");
        var lines=db.rows("select * from picking_line where picking_id=? order by part_code,bin",id);
        require(!lines.isEmpty(),"缺少实发明细");
        for(var line:lines){
            String part=(String)line.get("part_code"),bin=(String)line.get("bin");
            int qty=(int)line.get("qty");
            accounts.lock(part);
            accounts.post(actor,wh,part,bin,-qty,null,voucher,"出库",oid,null);
        }
        return voucher;
    }
}
