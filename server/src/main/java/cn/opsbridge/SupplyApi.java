package cn.opsbridge;

import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;

import static cn.opsbridge.Db.*;
import static cn.opsbridge.StockAccounting.*;

/** Cross-site transfers and purchases share the same warehouse posting boundary. */
@RestController
@RequestMapping("/api/v1/supply")
@Transactional
class SupplyApi {
    private final Db db;
    private final StockAccounting stock;
    private final ObjectMapper json;
    SupplyApi(Db db,StockAccounting stock,ObjectMapper json){
        this.db=db;this.stock=stock;this.json=json;
    }
    record Scope(String actor,boolean store,boolean dual,boolean price,List<String> warehouses){}
    private Scope scope(Authentication auth,boolean write){
        String actor=auth.getName();
        var user=db.one("select role_code,site_code,extra_site,warehouse_scope from staff where username=? and enabled=true"+(write?" for update":""),actor);
        String role=(String)user.get("role_code");
        var wh=db.warehouses(actor);
        allow(Set.of("STORE","CHIEF").contains(role)&&!wh.isEmpty());
        boolean dual=role.equals("CHIEF") && "*".equals(user.get("warehouse_scope"))
            && Set.of("MAIN","EAST").contains(user.get("site_code"))
            && ("MAIN".equals(user.get("site_code"))?"EAST":"MAIN").equals(user.get("extra_site"));
        return new Scope(actor,role.equals("STORE"),dual,db.canPrice(actor),wh);
    }

    @GetMapping
    @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    Map<String,Object> overview(Authentication auth){
        Scope s=scope(auth,false);
        String visible="('"+String.join("','",s.warehouses)+"')";
        var transfers=db.rows("""
            select id,source,target,part_code as partCode,from_bin as fromBin,to_bin as toBin,
             qty,received,status,version,applicant,approver,sender,ship_voucher as voucher,created_at as createdAt
            """+(s.price?",amount,received_amount as receivedAmount":"")+
            " from stock_transit where "+(s.dual?"1=1":"source in "+visible+" or target in "+visible)+
            " order by case when status in ('已签收','已退回','已核销','已驳回') then 1 else 0 end,id desc");
        var purchases=s.price?db.rows("""
            select p.id,p.warehouse,p.bin,s.part_code as partCode,s.name as supplier,p.price,p.qty,p.received,
              p.version,p.status,p.applicant,p.approver,p.created_at as createdAt
            from purchase_request p join stock_supplier s on s.id=p.supplier_id where p.warehouse in
            """+visible+" order by p.id desc"):List.of();
        return Map.of("dual",s.dual,"warehouses",s.warehouses,"price",s.price,
            "transfers",transfers,"purchases",purchases,"suppliers",s.price && s.store?
            db.rows("select id,name,part_code as partCode,quote from stock_supplier where enabled=true order by name"):List.of());
    }

    @GetMapping("/{type}/{id}")
    List<Map<String,Object>> history(Authentication auth,@PathVariable String type,@PathVariable long id){
        Scope s=scope(auth,false);
        if(type.equals("purchases")){
            allow(s.price&&s.warehouses.contains(db.one("select warehouse from purchase_request where id=?",id).get("warehouse")));
            return db.rows("select version,action,actor,qty,voucher,created_at as createdAt from purchase_event where purchase_id=? order by version",id);
        }
        require(type.equals("transits"),"未知单据");
        var row=db.one("select source,target from stock_transit where id=?",id);
        allow(s.dual||s.warehouses.contains(row.get("source"))||s.warehouses.contains(row.get("target")));
        return db.rows("select version,action,actor,qty,note,voucher,created_at as createdAt"+(s.price?",amount":"")+
            " from transit_event where transfer_id=? order by version",id);
    }

    @PostMapping({"/{type}","/{type}/{id}"})
    Map<String,String> command(Authentication auth,HttpServletRequest req,@PathVariable String type,
            @PathVariable(required=false) Long id,@RequestHeader("Idempotency-Key") String key,
            @RequestBody Map<String,Object> body) throws Exception {
        Scope s=scope(auth,true);
        boolean buy=type.equals("purchases");
        require(buy||type.equals("transits"),"未知单据");
        String action=id==null?"申请":text(body,"action");
        var row=id==null?body:db.one(buy?"select p.*,s.part_code from purchase_request p join stock_supplier s on p.supplier_id=s.id where p.id=? for update":
            "select * from stock_transit where id=? for update",id);
        if(buy){
            allow(s.price&&s.warehouses.contains(text(row,"warehouse")));
            allow(s.store?Set.of("申请","收货").contains(action):Set.of("批准","驳回").contains(action));
        }else{
            String from=text(row,"source"),to=text(row,"target");
            allow(switch(action){
                case "申请","发货" -> s.store&&s.warehouses.contains(from);
                case "签收","补收" -> s.store&&s.warehouses.contains(to)&&!s.actor.equals(row.get("sender"));
                case "批准","驳回","退回","核销" -> s.dual;
                default -> false;
            });
        }
        require((id==null)==action.equals("申请"),"请核对办理步骤");
        require(key.matches("[a-zA-Z0-9_.:-]{1,80}"),"操作标识无效");
        String path=req.getRequestURI();
        String data=path+"\n"+json.writeValueAsString(new TreeMap<>(body));
        String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data.getBytes(StandardCharsets.UTF_8)));
        db.run("insert into operation_log(actor,op_key,signature,route,request_id) values(?,?,?,?,?) on duplicate key update op_key=op_key",
            s.actor,key,hash,path,req.getAttribute("requestId"));
        var op=db.one("select signature,result_text from operation_log where actor=? and op_key=? for update",s.actor,key);
        require(hash.equals(op.get("signature")),"操作标识已用于其他内容");
        if(op.get("result_text")!=null)return Map.of("result",op.get("result_text").toString());
        if(id!=null)require(positive(body,"version")==asLong(row.get("version")),"单据已变更，请刷新后核对");
        String result=buy?purchase(s.actor,id,action,row,body):transfer(s.actor,id,action,row,body);
        db.run("update operation_log set result_text=? where actor=? and op_key=?",result,s.actor,key);
        return Map.of("result",result);
    }

    private String transfer(String actor,Long id,String action,Map<String,Object> row,Map<String,Object> body){
        String from=text(row,"source"),to=text(row,"target");
        String note=body.containsKey("note")?text(body,"note"):"";
        require(note.length()<=500,"说明不能超过 500 字");
        int qty=positive(row,"qty"),units=0,version=1;
        BigDecimal cost=BigDecimal.ZERO;
        String voucher=null;
        if(id==null){
            table(to);
            require(from.equals("WH03")!=to.equals("WH03"),"同园区请使用即时调拨");
            String code=text(body,"partCode");
            String out=bin(text(body,"fromBin")),in=bin(text(body,"toBin"));
            db.one("select qty from "+table(from)+" where part_code=? and bin=?",code,out);
            id=db.insert("insert into stock_transit(source,target,part_code,from_bin,to_bin,qty,applicant) values(?,?,?,?,?,?,?)",
                from,to,code,out,in,qty,actor);
            units=qty;
        }else{
            version=positive(row,"version")+1;
            String state=text(row,"status"),code=text(row,"part_code");
            int received=(int)row.get("received");
            var total=(BigDecimal)row.get("amount");
            switch(action){
                case "批准","驳回" -> {
                    allow(!actor.equals(row.get("applicant")));
                    require(state.equals("待审批"),"审批已处理");
                    db.run("update stock_transit set status=?,approver=? where id=?",action.equals("批准")?"待发货":"已驳回",actor,id);
                }
                case "发货" -> {
                    require(state.equals("待发货"),"请先审批，已发货请勿重复提交");
                    units=qty;
                    stock.lock(code);
                    voucher=voucher("FH");
                    cost=stock.post(actor,from,code,text(row,"from_bin"),-qty,null,voucher,"跨园调出",null,null);
                    db.run("update stock_transit set status='在途',sender=?,amount=?,ship_voucher=? where id=?",actor,cost,voucher,id);
                }
                case "签收","补收" -> {
                    require(state.equals(action.equals("签收")?"在途":"差异待查"),"当前不可签收");
                    require(body.get("qty") instanceof Integer n && n>=0 && n<=qty-received && (n>0||action.equals("签收")),"实收数量超出未结范围");
                    units=(int)body.get("qty");
                    int after=received+units;
                    require(after==qty||!note.isBlank(),"短收请记录差异原因");
                    BigDecimal credited=proportion(total,after,qty);
                    cost=credited.subtract((BigDecimal)row.get("received_amount"));
                    if(units>0){
                        stock.lock(code);
                        voucher=voucher("QS");
                        stock.post(actor,to,code,text(row,"to_bin"),units,cost,voucher,"跨园调入",null,null);
                    }
                    db.run("update stock_transit set status=?,received=?,received_amount=? where id=?",
                        after==qty?"已签收":"差异待查",after,credited,id);
                }
                case "退回","核销" -> {
                    require(state.equals("差异待查")&&!note.isBlank(),"请核对未结差额并填写复核依据");
                    allow(!actor.equals(row.get("sender"))&&!actor.equals(row.get("applicant"))&&
                        db.rows("select id from transit_event where transfer_id=? and actor=? and action in ('签收','补收')",id,actor).isEmpty());
                    units=qty-received;
                    cost=total.subtract((BigDecimal)row.get("received_amount"));
                    voucher=voucher("CY");
                    if(action.equals("退回")){
                        stock.lock(code);
                        stock.post(actor,from,code,text(row,"from_bin"),units,cost,voucher,"调拨退回",null,null);
                    }else db.enqueue("ERP","LOSS-"+id,"调拨损耗 "+voucher+" · "+code+" × "+units);
                    db.run("update stock_transit set status=? where id=?","已"+action,id);
                }
                default -> throw new IllegalArgumentException("无效操作");
            }
            db.run("update stock_transit set version=? where id=?",version,id);
        }
        db.run("insert into transit_event(transfer_id,version,action,actor,qty,amount,note,voucher) values(?,?,?,?,?,?,?,?)",
            id,version,action,actor,units,cost,note,voucher);
        return "DB-"+id+" · "+action+"成功"+(voucher==null?"":" · "+voucher);
    }

    private String purchase(String actor,Long id,String action,Map<String,Object> row,Map<String,Object> body){
        int version=1,units=0;
        String voucher=null;
        if(id==null){
            int supplier=positive(body,"supplierId");
            db.one("select id from stock_supplier where id=? and enabled=true for update",supplier);
            units=positive(body,"qty");
            BigDecimal price=money(body.get("price"));
            require(price.compareTo(new BigDecimal("1000000000000"))<0,"单价超出范围");
            id=db.insert("insert into purchase_request(warehouse,bin,supplier_id,qty,price,applicant) values(?,?,?,?,?,?)",
                text(body,"warehouse"),bin(text(body,"bin")),supplier,units,price,actor);
        }else{
            version=positive(row,"version")+1;
            if(action.equals("收货")){
                require("待收货".equals(row.get("status")),"请先完成采购审批");
                int remaining=positive(row,"qty")-(int)row.get("received");
                units=positive(body,"qty");
                require(units<=remaining,"收货不能超过采购余额");
                String code=text(row,"part_code");
                stock.lock(code);
                voucher=voucher("CG");
                stock.post(actor,text(row,"warehouse"),code,text(row,"bin"),units,
                    ((BigDecimal)row.get("price")).multiply(BigDecimal.valueOf(units)),voucher,"采购入库",null,asLong(row.get("supplier_id")));
                db.run("update purchase_request set status=?,received=received+?,version=? where id=?",
                    units==remaining?"已收货":"待收货",units,version,id);
            }else{
                allow(!actor.equals(row.get("applicant")));
                require("待审批".equals(row.get("status")),"当前不可审批");
                db.run("update purchase_request set status=?,approver=?,version=? where id=?",action.equals("批准")?"待收货":"已驳回",actor,version,id);
            }
        }
        db.run("insert into purchase_event(purchase_id,version,action,actor,qty,voucher) values(?,?,?,?,?,?)",id,version,action,actor,units,voucher);
        return "CG-"+id+" · "+action+"成功"+(voucher==null?"":" · "+voucher);
    }
}
