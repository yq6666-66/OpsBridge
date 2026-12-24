package cn.opsbridge;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;
import static cn.opsbridge.Db.*;

@RestController
@RequestMapping("/api/v1/implementation")
class ImplementationApi {
    private final Db db;
    private final ImportAccess access;
    private final ObjectMapper json;
    @Value("${ops.demo}") boolean demo;

    ImplementationApi(Db db, ImportAccess access, ObjectMapper json){
        this.db=db;
        this.access=access;
        this.json=json;
    }

    private long count(String sql,Object... params){
        return db.jdbc.queryForObject(sql,Long.class,params);
    }

    private Map<String,Object> user(String actor,boolean write){
        var u=db.one("select role_code,site_code,area_scope from staff where enabled=true and username=?"+
            (write?" for update":""),actor);
        allow("ADMIN".equals(u.get("role_code")) || (!write && access.active(actor)));
        return u;
    }

    private record Check(String name,String detail,String page,boolean ok){}

    /** Read-only diagnostics. Never initialize missing books or silently repair a difference. */
    private long discrepancies(String wh){
        String bins=switch(wh){
            case "WH01" -> "stock";
            case "WH02" -> "stock_aux_bin";
            case "WH03" -> "stock_east_bin";
            default -> throw new IllegalArgumentException("仓库无效");
        };
        return count("""
            with physical as (select part_code,sum(qty) units from %s group by part_code),
            flow as (select part_code,sum(delta) units,sum(amount) cost
                     from stock_movement where warehouse=? group by part_code),
            book as (select part_code,qty,amount from stock_book where warehouse=?),
            codes as (select part_code from physical union select part_code from flow union select part_code from book)
            select count(*) from codes c left join physical p using(part_code)
            left join flow f using(part_code) left join book b using(part_code)
            where coalesce(p.units,0)<>coalesce(b.qty,0) or coalesce(f.units,0)<>coalesce(b.qty,0)
               or coalesce(f.cost,0)<>coalesce(b.amount,0)
            """.formatted(bins),wh,wh);
    }

    @GetMapping
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    Map<String,Object> view(Authentication auth){
        String actor=auth.getName();
        var u=user(actor,false);
        String site=u.get("site_code").toString(),area=u.get("area_scope").toString();
        var result=new LinkedHashMap<String,Object>();
        result.put("site",site);
        result.put("area",area);
        result.put("actor",actor);
        result.put("observedAt",Instant.now().toString());
        result.put("demo",demo);
        result.put("schema",db.one("select version from flyway_schema_history where success=true and version is not null order by installed_rank desc limit 1").get("version"));
        result.put("batches",db.rows("""
            select batch_id as batchId,template_type as templateType,row_count as rowCount,error_count as errorCount,
                status,voucher_no as voucher,created_at as createdAt
            from import_batch where operator_name=? order by created_at desc,batch_id desc limit 20
            """,actor));
        var checks=new ArrayList<Check>();
        result.put("checks",checks);
        long invalid=count("select count(*) from import_batch where operator_name=? and status='INVALID'",actor);
        long pending=count("select count(*) from import_batch where operator_name=? and status='READY'",actor);
        checks.add(new Check("我的迁移批次","预检未通过 "+invalid+" 批，待确认 "+pending+" 批","imports",invalid+pending==0));
        long mismatched=count("""
            select count(*) from import_batch b where operator_name=? and template_type='OPENING' and status='COMMITTED'
            and (select count(*) from stock_ledger l where l.voucher=b.voucher_no and l.kind='OPENING')<>b.row_count
            """,actor);
        long committed=count("select count(*) from import_batch where operator_name=? and template_type='OPENING' and status='COMMITTED'",actor);
        if(committed>0)checks.add(new Check("我的期初凭证","已入账 "+committed+" 批，流水行数不符 "+mismatched+" 批","imports",mismatched==0));
        if(!"ADMIN".equals(u.get("role_code")))return result;

        var required=new LinkedHashMap<String,String>();
        required.put("PATROL","巡检员"); required.put("CHIEF","主管"); required.put("TECH","维修员");
        required.put("STORE","仓管员"); required.put("QA","验收员");
        var assigned=db.jdbc.queryForList("""
            select distinct role_code from staff where enabled=true and must_change=false and site_code=?
               and (?='*' or area_scope='*' or area_scope=?)
            """,String.class,site,area,area);
        required.keySet().removeAll(assigned);
        checks.add(new Check("初始岗位",required.isEmpty()?"五类岗位均有可登录账号":"缺少 "+String.join("、",required.values()),"users",required.isEmpty()));
        long devices=count("select count(*) from device where site_code=? and (?='*' or area=?) and lifecycle='已启用'",site,area,area);
        long categories=count("select count(*) from category where enabled=true");
        checks.add(new Check("启用设备","当前范围 "+devices+" 台","devices",devices>0));
        checks.add(new Check("故障字典","已启用 "+categories+" 项","dict",categories>0));
        for(String wh:List.of("WH01","WH02","WH03")){
            if(!db.warehouse(actor,wh))continue;
            long drift=discrepancies(wh);
            long entries=count("select count(*) from stock_book where warehouse=?",wh);
            checks.add(new Check(wh+" 库存对账","账簿 "+entries+" 项，库位、账簿与流水不符 "+drift+" 项","stock",drift==0&&entries>0));
            var transit=db.one("""
                select coalesce(sum(case when status='在途' then qty-received else 0 end),0) moving,
                    coalesce(sum(case when status='差异待查' then qty-received else 0 end),0) frozen
                from stock_transit where (source=? or target=?) and status in ('在途','差异待查')
                """,wh,wh);
            long frozen=((Number)transit.get("frozen")).longValue();
            checks.add(new Check(wh+" 调拨","涉及本仓的待收 "+transit.get("moving")+" 件，差异冻结 "+frozen+" 件","",frozen==0));
        }
        long retry=count("select count(*) from bridge_outbox where state='待人工补发'");
        checks.add(new Check("集成回执","待人工补发 "+retry+" 条","integration",retry==0));
        if(area.equals("*")){
            result.put("owners",db.rows("select username,name from staff where site_code=? and enabled=true order by username",site));
            long open=count("select count(*) from deployment_issue where site_code=? and state<>'已关闭'",site);
            checks.add(new Check("交接问题","本园区未关闭 "+open+" 项","",open==0));
            result.put("issues",db.rows("""
                 select id,problem,owner,reporter,state,version,created_at as createdAt,updated_at as updatedAt
                 from deployment_issue where site_code=? order by state='已关闭',id desc
                 """,site));
            result.put("events",db.rows("""
                 select e.issue_id as issueId,e.version,e.state,e.evidence,e.actor,e.created_at as createdAt
                 from deployment_issue_event e join deployment_issue i on i.id=e.issue_id
                 where i.site_code=? order by e.issue_id,e.version
                 """,site));
        }
        return result;
    }

    @PostMapping("/issues")
    @Transactional
    Map<String,Object> save(Authentication auth,@RequestBody Map<String,Object> data,
            @RequestHeader("Idempotency-Key") String key,HttpServletRequest request) throws Exception{
        String actor=auth.getName();
        var u=user(actor,true);
        allow("*".equals(u.get("area_scope")));
        String site=u.get("site_code").toString(),path=request.getRequestURI();
        require(key.matches("[a-zA-Z0-9_.:-]{1,80}"),"操作标识无效");
        String content=path+"\n"+site+"\n"+json.writeValueAsString(new TreeMap<>(data));
        String digest=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8)));
        db.run("insert into operation_log(actor,op_key,signature,route,request_id) values(?,?,?,?,?) on duplicate key update op_key=op_key",
            actor,key,digest,path,request.getAttribute("requestId"));
        var prev=db.one("select signature,result_text from operation_log where actor=? and op_key=? for update",actor,key);
        require(digest.equals(prev.get("signature")),"原操作内容不一致");
        if(prev.get("result_text")!=null)return Map.of("id",Long.parseLong(prev.get("result_text").toString()));
        String state=text(data,"state"),note=text(data,"note");
        require(note.length()<=500,"记录限 500 字");
        long id;
        int version;
        if(!data.containsKey("id")){
            String owner=text(data,"owner");
            require(state.equals("待处理"),"新问题须为待处理");
            require(count("select count(*) from staff where username=? and enabled=true and site_code=?",owner,site)>0,"请核对处理人");
            id=db.insert("insert into deployment_issue(site_code,problem,owner,reporter) values(?,?,?,?)",site,note,owner,actor);
            version=1;
        }else{
            id=positive(data,"id");
            var row=db.one("select version,state from deployment_issue where site_code=? and id=? for update",site,id);
            version=positive(data,"version");
            require(version==(int)row.get("version"),"问题已更新，请重新核对");
            boolean valid=switch(row.get("state").toString()){
                case "待处理" -> state.equals("待复测");
                case "待复测" -> state.equals("已关闭")||state.equals("待处理");
                default -> false;
            };
            require(valid,"当前状态不允许此操作");
            db.run("update deployment_issue set state=?,version=? where id=?",state,++version,id);
        }
        db.run("insert into deployment_issue_event(issue_id,version,state,evidence,actor) values(?,?,?,?,?)",id,version,state,note,actor);
        db.run("update operation_log set result_text=? where actor=? and op_key=?",Long.toString(id),actor,key);
        return Map.of("id",id);
    }
}
