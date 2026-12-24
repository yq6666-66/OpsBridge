package cn.opsbridge;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import static cn.opsbridge.Db.*;

/** Uses one part lock for all warehouses so opposite transfers cannot deadlock. */
@Component
class StockAccounting implements ApplicationRunner {
    static final String MAIN="WH01", AUX="WH02";
    private final Db db;

    StockAccounting(Db db){this.db=db;}

    static String voucher(String prefix){
        return prefix+"-"+UUID.randomUUID().toString().replace("-","").toUpperCase(Locale.ROOT);
    }
    static long asLong(Object value){return ((Number)value).longValue();}
    static BigDecimal money(Object input){
        if(!(input instanceof Number n))throw new IllegalArgumentException("请填写金额");
        BigDecimal v=new BigDecimal(n.toString());
        require(v.scale()<=2 && v.signum()>=0 && v.compareTo(new BigDecimal("1000000000000"))<0,
                "金额应为非负数，最多保留两位小数");
        return v;
    }
    static String bin(String code){
        require(Set.of("A01","A02","B01").contains(code),"请选择有效库位");
        return code;
    }
    static String table(String warehouse){
        if("WH03".equals(warehouse))return "stock_east_bin";
        require(Set.of(MAIN,AUX).contains(warehouse),"仓库不存在");
        return MAIN.equals(warehouse)?"stock":"stock_aux_bin";
    }
    static BigDecimal proportion(BigDecimal amount,long n,long total){
        require(total>0 && n>=0,"缺少计价依据");
        return amount.multiply(BigDecimal.valueOf(n)).divide(BigDecimal.valueOf(total),2,RoundingMode.HALF_UP);
    }

    // On upgrade reject an inconsistent prior ledger. Opening imports and demo rows added
    // after startup are also recovered at their first use, under the same part lock.
    @Override @Transactional
    public void run(ApplicationArguments ignored){
        for(String code:db.jdbc.queryForList("select distinct part_code from stock_ledger order by part_code",String.class)){
            lock(code);
        }
        var missing=db.rows("""
            select s.part_code from stock s left join stock_book b
              on b.part_code=s.part_code and b.warehouse='WH01' where s.qty<>0 and b.part_code is null
            """);
        require(missing.isEmpty(),"存在未提供期初流水的物料，请先核对余额");
        verifyTransit();
        for(String wh:List.of(MAIN,AUX,"WH03")){
            require(db.rows("select part_code from (select part_code from "+table(wh)+" where qty<>0 union select part_code from stock_movement where warehouse=?) t where not exists(select 1 from stock_book b where b.warehouse=? and b.part_code=t.part_code)",wh,wh).isEmpty(),"存在未建账库存 · "+wh);
            var drift=db.rows("""
                select b.part_code from stock_book b
                left join (select part_code,sum(delta) as units,sum(amount) as cost
                           from stock_movement where warehouse=? group by part_code) m on b.part_code=m.part_code
                left join (select part_code,sum(qty) as units from
                """+table(wh)+"""
                 group by part_code) p on b.part_code=p.part_code
                where b.warehouse=? and (b.qty<>coalesce(p.units,0) or b.qty<>coalesce(m.units,0)
                   or b.amount<>coalesce(m.cost,0))
                """,wh,wh);
            require(drift.isEmpty(),"库存数量或金额与流水不符 · "+wh+" · "+drift);
        }
    }

    // Transfer rows and their immutable receipts must agree across restores.
    private void verifyTransit(){
        var mismatches=db.rows("""
            select t.id from stock_transit t
            left join (select transfer_id,max(version) as latest,count(*) as entries,
                sum(case when action='发货' then qty else 0 end) as sent,
                sum(case when action='发货' then amount else 0 end) as sent_cost,
                sum(case when action in ('签收','补收') then qty else 0 end) as credited,
                sum(case when action in ('签收','补收') then amount else 0 end) as credited_cost,
                sum(case when action in ('退回','核销') then qty else 0 end) as resolved,
                sum(case when action in ('退回','核销') then amount else 0 end) as resolved_cost
                from transit_event group by transfer_id) e on e.transfer_id=t.id
            where e.latest is null or e.latest<>t.version or e.entries<>t.version
              or e.sent<>case when t.sender is null then 0 else t.qty end
              or e.sent_cost<>t.amount or e.credited<>t.received or e.credited_cost<>t.received_amount
              or (t.status in ('已退回','已核销','已签收') and
                 (e.credited+e.resolved<>t.qty or e.credited_cost+e.resolved_cost<>t.amount))
            limit 1
            """);
        require(mismatches.isEmpty(),"调拨单与签收记录不符 · "+mismatches);
        require(db.rows("""
            select e.id from transit_event e join stock_transit t on t.id=e.transfer_id
            left join stock_movement m on m.voucher=e.voucher and m.part_code=t.part_code
              and m.warehouse=case when e.action in ('发货','退回') then t.source else t.target end
            where e.action in ('发货','签收','补收','退回') and e.qty>0 and
              (m.id is null or abs(m.delta)<>e.qty or abs(m.amount)<>e.amount)
            limit 1
            """).isEmpty(),"跨园调拨凭证缺失或金额不符");
    }

    void lock(String code){
        var part=db.one("select code from part where code=? for update",code);
        require(code.equals(part.get("code")),"请使用原始物料编码");
        if(db.rows("select qty from stock_book where warehouse='WH01' and part_code=?",code).isEmpty()){
            long qty=0;
            BigDecimal value=BigDecimal.ZERO;
            for(var r:db.rows("""
                select l.*, p.order_id from stock_ledger l left join picking p on p.issue_no=l.voucher
                where l.part_code=? order by l.created_at,l.id
                """,code)){
                int delta=(int)r.get("delta");
                BigDecimal amount;
                if(delta<0){
                    require(qty>=-delta && r.get("order_id")!=null,"历史出库缺少余额或原工单 · "+code);
                    amount=proportion(value,-delta,qty).negate();
                }else{
                    require(r.get("price")!=null || delta==0,"期初或采购流水缺价 · "+code);
                    amount=delta==0?BigDecimal.ZERO:money(r.get("price")).multiply(BigDecimal.valueOf(delta));
                }
                qty+=delta;
                value=value.add(amount);
                db.run("""
                    insert into stock_movement(warehouse,voucher,part_code,bin,delta,amount,kind,order_id,actor,created_at)
                    select 'WH01',voucher,part_code,bin,delta,?,kind,?,actor,created_at from stock_ledger where id=?
                    """,amount,r.get("order_id"),r.get("id"));
            }
            long physical=db.jdbc.queryForObject("select coalesce(sum(qty),0) from stock where part_code=?",Long.class,code);
            require(qty==physical,"历史流水与仓库余额不一致 · "+code);
            // Do not create a zero book when stock has never been initialized.
            if(physical!=0 || !db.rows("select id from stock_ledger where part_code=? limit 1",code).isEmpty())
                db.run("insert into stock_book values('WH01',?,?,?)",code,qty,value);
        }
    }

    void ensureVisibleBooks(){
        for(String code:db.jdbc.queryForList("""
            select distinct s.part_code from stock_ledger s left join stock_book b
             on b.warehouse='WH01' and s.part_code=b.part_code
            where b.part_code is null order by s.part_code
            """,String.class))lock(code);
    }

    void open(String warehouse,String code,String bin){
        require(db.rows("""
            select id from stock_take where warehouse=? and part_code=? and bin=?
              and status in ('待录入','待复核') for update
            """,warehouse,code,bin).isEmpty(),"库位盘点冻结中 · "+warehouse+" / "+code+" / "+bin);
    }

    /** Caller holds the part lock. Transfer/reversal supplies an exact extended amount. */
    BigDecimal post(String actor,String wh,String code,String bin,int delta,BigDecimal amount,
                    String voucher,String kind,Long order,Long supplier){
        open(wh,code,bin);
        String relation=table(wh);
        var balance=db.rows("select qty,threshold from "+relation+" where part_code=? and bin=? for update",code,bin);
        int current=balance.isEmpty()?0:(int)balance.getFirst().get("qty");
        int threshold=balance.isEmpty()?0:(int)balance.getFirst().get("threshold");
        long remaining=(long)current+delta;
        require(remaining>=0,"库存不足 · "+code+" / "+bin+" 缺 "+(-remaining)+" 件，整单未出库");
        require(remaining<=Integer.MAX_VALUE,"超出库位容量");
        var books=db.rows("select * from stock_book where warehouse=? and part_code=? for update",wh,code);
        long before=books.isEmpty()?0:asLong(books.getFirst().get("qty"));
        BigDecimal prior=books.isEmpty()?BigDecimal.ZERO:(BigDecimal)books.getFirst().get("amount");
        if(amount==null)amount=delta==0?BigDecimal.ZERO:proportion(prior,Math.abs(delta),before);
        BigDecimal change=delta<0?amount.negate():amount;
        require(prior.add(change).signum()>=0 && before+delta>=0,"仓库账面不符");
        if(books.isEmpty())db.run("insert into stock_book values(?,?,?,?)",wh,code,delta,change);
        else db.run("update stock_book set qty=qty+?,amount=amount+? where warehouse=? and part_code=?",delta,change,wh,code);
        if(balance.isEmpty())db.run("insert into "+relation+" values(?,?,?,0)",code,bin,delta);
        else db.run("update "+relation+" set qty=? where part_code=? and bin=?",remaining,code,bin);
        long movement=db.insert("""
            insert into stock_movement(warehouse,voucher,part_code,bin,delta,amount,kind,order_id,supplier_id,actor)
            values(?,?,?,?,?,?,?,?,?,?)
            """,wh,voucher,code,bin,delta,change,kind,order,supplier,actor);
        db.enqueue("ERP","STOCK-"+movement,
            kind+" · "+voucher+" · "+wh+" / "+code+" / "+bin+" 数量变动 "+delta);
        if(MAIN.equals(wh)){
            BigDecimal unit=delta==0?null:amount.divide(BigDecimal.valueOf(Math.abs(delta)),2,RoundingMode.HALF_UP);
            db.run("insert into stock_ledger(voucher,part_code,bin,delta,price,kind,actor) values(?,?,?,?,?,?,?)",
                    voucher,code,bin,delta,unit,kind,actor);
        }
        warning(actor,wh,code,bin,order,current>threshold,remaining,threshold);
        return amount;
    }

    void warning(String actor,String wh,String code,String bin,Long order,boolean previouslyAbove,long remaining,int threshold){
        String ref="LOW"+wh+":"+code+":"+bin;
        if(previouslyAbove && remaining<=threshold)
            db.notify(actor,"库存预警 · "+wh+" / "+code+" / "+bin+" 余 "+remaining+" 件",order,ref);
        if(remaining>threshold)db.finish(ref);
    }
}
