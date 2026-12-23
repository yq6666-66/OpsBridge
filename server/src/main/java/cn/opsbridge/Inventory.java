package cn.opsbridge;

import java.math.BigDecimal;
import java.util.*;
import org.springframework.stereotype.Service;
import static cn.opsbridge.Db.*;

@Service
class Inventory {
    final Db db;
    final WorkOrders orders;
    Inventory(Db db,WorkOrders orders){this.db=db;this.orders=orders;}

    private String number(String prefix){return prefix+"-"+UUID.randomUUID().toString().substring(0,12).toUpperCase();}

    String receipt(String actor,String role,Map<String,Object> data){
        allow(role.equals("STORE"));
        String part=text(data,"partCode"),bin=text(data,"bin");
        require(Set.of("A01","A02","B01").contains(bin),"请选择有效库位");
        int qty=positive(data,"qty");
        if(!(data.get("price") instanceof Number n))throw new IllegalArgumentException("请输入原价");
        var price=new BigDecimal(n.toString());
        require(price.scale()<=2 && price.signum()>=0 && price.compareTo(new BigDecimal("1000000000000"))<0,"原价无效");
        db.one("select code from part where code=? for update",part);
        if(db.jdbc.update("update stock set qty=qty+? where part_code=? and bin=?",qty,part,bin)==0)
            db.run("insert into stock values(?,?,?,0)",part,bin,qty);
        String voucher=number("RK");
        db.run("insert into stock_ledger(voucher,part_code,bin,delta,price,kind,actor) values(?,?,?,?,?,'入库',?)",voucher,part,bin,qty,price,actor);
        return voucher;
    }

    String apply(String actor,String role,Map<String,Object> data){
        int id=positive(data,"orderId");
        var order=db.one("select * from work_order where id=? for update",id);
        allow(role.equals("TECH") && actor.equals(order.get("assignee")));
        require(order.get("status").equals("维修中"),"仅维修中可领料");
        var items=data.getOrDefault("items",List.of(data));
        if(!(items instanceof List<?> lines) || lines.isEmpty() || lines.size()>50)throw new IllegalArgumentException("请选择 1 至 50 条明细");
        long pick=db.insert("insert into picking(order_id,applicant) values(?,?)",id,actor);
        for(var row:lines){
            if(!(row instanceof Map<?,?> fields))throw new IllegalArgumentException("请检查领料明细");
            @SuppressWarnings("unchecked") var line=(Map<String,?>)fields;
            String part=text(line,"partCode"),bin=text(line,"bin");
            db.one("select qty from stock where part_code=? and bin=?",part,bin);
            db.run("insert into picking_item values(?,?,?,?)",pick,part,bin,positive(line,"qty"));
        }
        orders.log(id,actor,"申请领料","领料单 #"+pick);
        db.notify(db.receiver("CHIEF",actor),"领料待审批 · "+order.get("no"),(long)id,"PK"+pick);
        return Long.toString(pick);
    }

    String handle(String actor,String role,long id,Map<String,Object> data){
        String action=text(data,"action");
        long oid=((Number)db.one("select order_id from picking where id=?",id).get("order_id")).longValue();
        var order=db.one("select * from work_order where id=? for update",oid);
        var pick=db.one("select * from picking where id=? for update",id);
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
                next="已出库";issue=issue(actor,id,oid);
            }
            default -> throw new IllegalArgumentException("未知领料操作");
        }
        db.run("update picking set status=?,issue_no=? where id=?",next,issue,id);
        db.finish("PK"+id);
        if(next.equals("待出库")) db.notify(db.receiver("STORE",actor),"待出库 · "+order.get("no"),oid,"PK"+id);
        orders.log(oid,actor,"领料"+action,"领料单 #"+id+(issue==null?"":" · "+issue));
        return issue==null?next:issue;
    }

    // The parent order and picking are already locked. Lock balances in a stable order.
    private String issue(String actor,long id,long oid){
        String voucher=number("CK");
        var lines=db.rows("select * from picking_item where picking_id=? order by part_code,bin",id);
        require(!lines.isEmpty(),"缺少实发明细");
        for(var line:lines){
            var part=line.get("part_code");var bin=line.get("bin");int qty=(int)line.get("qty");
            var stock=db.one("select * from stock where part_code=? and bin=? for update",part,bin);
            int initial=(int)stock.get("qty"),threshold=(int)stock.get("threshold");
            require(initial>=qty,"库存不足 · "+part+" / "+bin+" 缺 "+(qty-initial)+" 件，整单未出库");
            db.run("update stock set qty=qty-? where part_code=? and bin=?",qty,part,bin);
            db.run("insert into stock_ledger(voucher,part_code,bin,delta,kind,actor) values(?,?,?,?,'出库',?)",voucher,part,bin,-qty,actor);
            if(initial>threshold && initial-qty<=threshold)
                db.notify(actor,"库存预警 · "+part+" / "+bin+" 余 "+(initial-qty)+" 件",oid,"LOW"+voucher);
        }
        return voucher;
    }
}
