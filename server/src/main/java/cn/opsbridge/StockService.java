package cn.opsbridge;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static cn.opsbridge.Db.*;
import static cn.opsbridge.StockAccounting.*;

@Service
@Transactional
public class StockService {
    private final Db db;
    private final StockAccounting accounting;

    StockService(Db db,StockAccounting accounting){this.db=db;this.accounting=accounting;}

    public boolean pending(long orderId){
        return !pendingReferences(orderId).isEmpty();
    }

    public List<String> pendingReferences(long orderId){
        return db.rows("""
            select r.id from stock_return r join stock_movement m on m.id=r.issue_line_id
            where m.order_id=? and r.voucher is null order by r.id
            """,orderId).stream().map(r -> "TH-"+r.get("id")).toList();
    }

    /** Caller verifies device and price access. Confirmed totals require both approvals. */
    public Map<String,Object> cost(long orderId){
        var result=db.one("""
            select w.status,l.hours,l.rate,l.reviewer,
             (select coalesce(-sum(m.amount),0) from stock_movement m where m.order_id=w.id) as material
            from work_order w left join labor_entry l on l.order_id=w.id where w.id=?
            """,orderId);
        BigDecimal materials=new BigDecimal(result.get("material").toString()).setScale(2);
        BigDecimal labor=result.get("reviewer")==null?BigDecimal.ZERO:
            ((BigDecimal)result.get("hours")).multiply((BigDecimal)result.get("rate")).setScale(2,RoundingMode.HALF_UP);
        return Map.of("material",materials,"labor",labor,"total",materials.add(labor),
                "confirmed","已验收".equals(result.get("status")) && result.get("reviewer")!=null);
    }

    private Map<String,Object> order(String actor,long id,boolean owner){
        var w=db.one("select * from work_order where id=? for update",id);
        allow(db.allowed(actor,(String)w.get("device_code")) && !db.warehouses(actor).isEmpty());
        if(owner)allow(actor.equals(w.get("assignee")));
        return w;
    }

    String requestReturn(String actor,Map<String,Object> input){
        int line=positive(input,"issueLineId"),qty=positive(input,"qty");
        long orderId=asLong(db.one("select order_id from stock_movement where id=? and kind='出库'",line).get("order_id"));
        var w=order(actor,orderId,true);
        require("维修中".equals(w.get("status")),"提交完工后无法申请退料");
        var m=db.one("select * from stock_movement where id=? for update",line);
        allow(db.warehouse(actor,(String)m.get("warehouse")));
        long reserved=db.jdbc.queryForObject("select coalesce(sum(qty),0) from stock_return where issue_line_id=?",Long.class,line);
        long max=-asLong(m.get("delta"))-reserved;
        require(qty<=max,"超过可退量，可再申请 "+max+" 件");
        long id=db.insert("insert into stock_return(issue_line_id,qty,applicant) values(?,?,?)",line,qty,actor);
        String recipient=db.materialsReceiver("STORE",actor,(String)w.get("device_code"),(String)m.get("warehouse"));
        db.notify(recipient,"退料核收 · TH-"+id,orderId,"TH"+id);
        log(orderId,actor,"退料申请","TH-"+id+" · "+m.get("part_code")+" × "+qty);
        return "TH-"+id;
    }

    private void log(long id,String actor,String action,String note){
        db.run("insert into order_event(order_id,actor,action,note) values(?,?,?,?)",id,actor,action,note);
    }

    String receive(String actor,long id){
        var m=db.one("""
            select m.* from stock_movement m join stock_return r on m.id=r.issue_line_id where r.id=?
            """,id);
        long oid=asLong(m.get("order_id"));
        var w=order(actor,oid,false);
        var ret=db.one("select * from stock_return where id=? for update",id);
        allow(!actor.equals(ret.get("applicant")));
        if(ret.get("voucher")!=null)return ret.get("voucher").toString();
        require("维修中".equals(w.get("status")),"工单非维修中，请核对单据");
        int qty=(int)ret.get("qty");
        long received=db.jdbc.queryForObject("""
            select coalesce(sum(qty),0) from stock_return where issue_line_id=? and voucher is not null
            """,Long.class,m.get("id"));
        long issued=-asLong(m.get("delta"));
        require(received+qty<=issued,"累计核收超过原实发数量");
        // Rounding the cumulative value once makes a split return conserve the last cent.
        var original=((BigDecimal)m.get("amount")).abs();
        var value=proportion(original,received+qty,issued).subtract(proportion(original,received,issued));
        String code=(String)m.get("part_code"),voucher=voucher("TH");
        accounting.lock(code);
        allow(db.warehouse(actor,(String)m.get("warehouse")));
        accounting.post(actor,(String)m.get("warehouse"),code,(String)m.get("bin"),qty,value,voucher,"退料",oid,null);
        db.run("update stock_return set voucher=?,receiver=? where id=?",voucher,actor,id);
        db.finish("TH"+id);
        log(oid,actor,"退料核收","TH-"+id+" · "+voucher);
        return voucher;
    }

    String transfer(String actor,Map<String,Object> input){
        String source=text(input,"fromWarehouse"),target=text(input,"toWarehouse");
        allow(db.warehouse(actor,source) && db.warehouse(actor,target));
        require(!source.equals("WH03")&&!target.equals("WH03"),"跨园区请使用在途签收");
        require(!source.equals(target),"请选择不同的调出仓和调入仓");
        String code=text(input,"partCode"),out=bin(text(input,"fromBin")),in=bin(text(input,"toBin"));
        int qty=positive(input,"qty");
        accounting.lock(code);
        String voucher=voucher("DB");
        var amount=accounting.post(actor,source,code,out,-qty,null,voucher,"调出",null,null);
        accounting.post(actor,target,code,in,qty,amount,voucher,"调入",null,null);
        return voucher;
    }

    String threshold(String actor,Map<String,Object> input){
        String wh=text(input,"warehouse"),code=text(input,"partCode"),bin=bin(text(input,"bin"));
        allow(db.warehouse(actor,wh));
        require(input.get("threshold") instanceof Integer n && n>=0,"库存下限应为非负整数");
        int next=(int)input.get("threshold");
        accounting.lock(code);
        var row=db.one("select qty,threshold from "+table(wh)+" where part_code=? and bin=? for update",code,bin);
        db.run("update "+table(wh)+" set threshold=? where part_code=? and bin=?",next,code,bin);
        int qty=(int)row.get("qty");
        accounting.warning(actor,wh,code,bin,null,qty>(int)row.get("threshold"),qty,next);
        return "库存下限 "+next;
    }

    String startTake(String actor,Map<String,Object> input){
        String wh=text(input,"warehouse"),code=text(input,"partCode"),bin=bin(text(input,"bin"));
        allow(db.warehouse(actor,wh));
        accounting.lock(code);
        accounting.open(wh,code,bin);
        var row=db.one("select qty from "+table(wh)+" where part_code=? and bin=? for update",code,bin);
        return Long.toString(db.insert("""
            insert into stock_take(warehouse,part_code,bin,expected,actor,status) values(?,?,?,?,?,'待录入')
            """,wh,code,bin,row.get("qty"),actor));
    }

    String take(String actor,String role,String action,long id,Map<String,Object> data){
        var ref=db.one("select warehouse,part_code from stock_take where id=?",id);
        String wh=(String)ref.get("warehouse"),code=(String)ref.get("part_code");
        allow(db.warehouse(actor,wh));
        accounting.lock(code);
        var t=db.one("select * from stock_take where id=? for update",id);
        require(Set.of("待录入","待复核").contains(t.get("status")),"该盘点已处理");
        switch(action){
            case "count" -> {
                allow("STORE".equals(role) && actor.equals(t.get("actor")));
                require(t.get("actual")==null,"已录入实盘，请交主管复核");
                require(data.get("actual") instanceof Integer qty && qty>=0,"请输入非负整数");
                db.run("update stock_take set actual=?,status='待复核' where id=?",data.get("actual"),id);
                return "待复核";
            }
            case "cancel" -> {
                allow("CHIEF".equals(role) || actor.equals(t.get("actor")));
                String note=text(data,"note");
                require(note.length()<=500,"意见不超过 500 字");
                db.run("update stock_take set reviewer=?,note=?,status='已撤销' where id=?",actor,note,id);
                return "已撤销";
            }
            case "review" -> {
                allow("CHIEF".equals(role) && !actor.equals(t.get("actor")));
                require(t.get("actual")!=null,"请先录入实盘");
                String note=text(data,"note");
                require(note.length()<=500,"意见不超过 500 字");
                String bin=(String)t.get("bin"),voucher=voucher("PD");
                int delta=(int)t.get("actual")-(int)t.get("expected");
                BigDecimal approved=null;
                if(delta>0 && db.rows("select qty from stock_book where warehouse=? and part_code=? and qty>0",wh,code).isEmpty()){
                    allow(db.canPrice(actor));
                    require(data.containsKey("price"),"缺少账面成本，请核价后再复核");
                    approved=money(data.get("price")).multiply(BigDecimal.valueOf(delta));
                }
                db.run("update stock_take set reviewer=?,note=?,status='已复核',voucher=? where id=?",actor,note,voucher,id);
                if(delta!=0)accounting.post(actor,wh,code,bin,delta,approved,voucher,"盘点",null,null);
                return voucher;
            }
            default -> throw new IllegalArgumentException("无效盘点操作");
        }
    }

    String supplier(String actor,Map<String,Object> data){
        allow(db.canPrice(actor) && db.warehouse(actor,MAIN));
        String code=text(data,"partCode"),name=text(data,"name");
        require(name.length()<=100 && data.get("enabled") instanceof Boolean,"请核对供应商资料");
        int lead=positive(data,"leadDays");
        require(lead<=3650,"交货周期应在 1 至 3650 天内");
        accounting.lock(code);
        var quote=money(data.get("quote"));
        db.run("""
            insert into stock_supplier(name,part_code,quote,lead_days,enabled) values(?,?,?,?,?)
            on duplicate key update quote=?,lead_days=?,enabled=?
            """,name,code,quote,lead,data.get("enabled"),quote,lead,data.get("enabled"));
        return name;
    }

    String labor(String actor,Map<String,Object> input){
        int id=positive(input,"orderId");
        var order=order(actor,id,true);
        require(Set.of("维修中","待验收","已验收").contains(order.get("status")),"未开始维修");
        BigDecimal hours=money(input.get("hours"));
        require(hours.signum()>0 && hours.compareTo(new BigDecimal("1000000"))<0,"请填写有效工时");
        require(db.rows("select id from labor_entry where order_id=?",id).isEmpty(),"该单已登记，请核对原工时");
        long entry=db.insert("insert into labor_entry(order_id,actor,hours) values(?,?,?)",id,actor,hours);
        log(id,actor,"工时登记",hours+" 小时");
        return Long.toString(entry);
    }

    String reviewLabor(String actor,long id,Map<String,Object> input){
        allow(db.canPrice(actor));
        var entry=db.one("select * from labor_entry where id=?",id);
        long oid=asLong(entry.get("order_id"));
        order(actor,oid,false);
        allow(!actor.equals(entry.get("actor")));
        var rate=money(input.get("rate"));
        require(db.jdbc.update("update labor_entry set reviewer=?,rate=?,reviewed_at=current_timestamp where id=? and reviewer is null",
                actor,rate,id)==1,"本单工时已经核定");
        log(oid,actor,"工时核定","工时单 #"+id);
        return "已核定";
    }
}
