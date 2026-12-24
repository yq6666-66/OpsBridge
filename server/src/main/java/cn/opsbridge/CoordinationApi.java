package cn.opsbridge;

import java.time.Instant;
import java.util.*;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import static cn.opsbridge.Db.*;

@RestController
@RequestMapping("/api/v1")
class CoordinationApi {
    private final Db db;
    private final EnterpriseApi enterprise;
    CoordinationApi(Db db,EnterpriseApi enterprise){this.db=db;this.enterprise=enterprise;}

    @GetMapping("/enterprise/review-policies")
    List<Map<String,Object>> policies(Authentication auth){
        allow("ADMIN".equals(enterprise.role(auth.getName())));
        return db.rows("select * from order_policy order by revision desc limit 50");
    }

    @PostMapping("/enterprise/review-policies")
    @Transactional
    void publish(Authentication auth,@RequestBody Map<String,Object> body){
        String actor=auth.getName();
        allow("ADMIN".equals(enterprise.role(actor)));
        var amount=StockAccounting.money(body.get("amount"));
        String note=text(body,"note");
        require(amount.signum()>0 && note.length()<=300,"复审起点必须大于零，原因限 300 字");
        int version=positive(body,"version");
        var current=db.one("select revision,review_limit from order_policy order by revision desc limit 1 for update");
        require(current.get("revision").equals(version),"复审规则已变化，请刷新后核对");
        require(amount.compareTo((java.math.BigDecimal)current.get("review_limit"))!=0,"金额未改变");
        db.run("insert into order_policy(revision,review_limit,actor,note) values(?,?,?,?)",version+1,amount,actor,note);
        enterprise.change("故障复审","复审起点","V"+version+" · "+current.get("review_limit"),
            "V"+(version+1)+" · "+amount+" · "+note,actor);
    }

    @GetMapping("/work-orders/{id}/coordination")
    @Transactional(readOnly=true)
    Map<String,Object> detail(Authentication auth,@PathVariable long id){
        String actor=auth.getName(),role=enterprise.role(actor);
        var w=db.one("""
            select device_code,status,reporter,assignee,version,policy_version,policy_limit,order_type,
                   last_urged from work_order where id=?""",id);
        String device=(String)w.get("device_code");
        allow(db.allowed(actor,device));
        boolean owner="TECH".equals(role)&&actor.equals(w.get("assignee"));
        boolean coordinator=owner||"CHIEF".equals(role);
        allow(coordinator || Set.of("QA","LEAD").contains(role) ||
            ("PATROL".equals(role)&&actor.equals(w.get("reporter"))) ||
            ("TECH".equals(role)&&!db.rows("select id from order_helper where order_id=? and helper=? and state='待协作'",id,actor).isEmpty()));
        var result=new LinkedHashMap<String,Object>();
        result.put("version",w.get("version"));
        if("FAULT".equals(w.get("order_type"))){
            result.put("revision",w.get("policy_version"));
            if(Set.of("CHIEF","LEAD").contains(role))result.put("amount",w.get("policy_limit"));
        }
        result.put("helpers",db.rows("""
            select id,helper,invited_by,state,instruction,invited_at,conclusion,closed_at
            from order_helper where order_id=? order by id desc""",id));
        if(coordinator&&"维修中".equals(w.get("status")))result.put("available",db.rows("""
            select s.username,s.name from staff s join device d on d.site_code=s.site_code and (s.area_scope='*' or d.area=s.area_scope)
            where d.code=? and s.enabled=true and s.role_code='TECH' and s.username<>?
            and not exists(select 1 from order_helper h where h.order_id=? and h.helper=s.username and h.state='待协作')
            order by s.username""",device,w.get("assignee"),id));
        result.put("lastUrged",w.get("last_urged"));
        return result;
    }

    // Called only after locking the parent order and checking its version.
    // Reuse the ordinary work-order command's transaction and operation receipt.
    static void coordinate(Db db,Map<String,Object> w,String actor,String role,Map<String,Object> body){
        String action=text(body,"action"),note=text(body,"note"),device=(String)w.get("device_code");
        String owner=(String)w.get("assignee"),status=(String)w.get("status");
        long id=((Number)w.get("id")).longValue();
        require(note.length()<=500,"协作内容限 500 字");
        boolean coordinator="CHIEF".equals(role) || ("TECH".equals(role)&&actor.equals(owner));
        String target;
        if("催办".equals(action)){
            allow("CHIEF".equals(role));
            require(Set.of("待接单","已接单","维修中").contains(status)&&owner!=null,"仅可催办已派发且未完工的工单");
            var last=w.get("last_urged");
            require(last==null || !Instant.parse(last.toString()).plusSeconds(300).isAfter(Instant.now()),"5 分钟内已催办");
            require(db.allowed(owner,device),"主修人员不可用，请核对授权");
            db.run("update work_order set last_urged=current_timestamp where id=?",id);
            db.finish("URGE"+id);
            db.notify(owner,"催办 · "+w.get("no"),id,"URGE"+id);
            target=owner;
        }else{
            require("维修中".equals(status),"仅维修中允许协作");
            if("发起协作".equals(action)){
                allow(coordinator);
                target=text(body,"helper");
                var peer=db.one("select username from staff where username=? and role_code='TECH' and enabled=true for update",target);
                allow(target.equals(peer.get("username"))&&!target.equals(owner)&&db.allowed(target,device));
                require(db.rows("select id from order_helper where order_id=? and helper=? and state='待协作'",id,target).isEmpty(),
                    "该维修员已有待协作任务");
                long task=db.insert("insert into order_helper(order_id,helper,invited_by,state,instruction) values(?,?,?,'待协作',?)",
                    id,target,actor,note);
                db.notify(target,"待协作 · "+w.get("no"),id,"HELP"+task);
            }else{
                int task=positive(body,"taskId");
                var assignment=db.one("select helper,state from order_helper where id=? and order_id=? for update",task,id);
                target=(String)assignment.get("helper");
                boolean completed="提交协作".equals(action);
                allow(completed ? "TECH".equals(role)&&actor.equals(target) : coordinator);
                require("待协作".equals(assignment.get("state")),"该协作已处理");
                db.run("update order_helper set state=?,conclusion=?,closed_at=current_timestamp where id=?",
                    completed?"已完成":"已取消",note,task);
                db.finish("HELP"+task);
                db.run("update inbox set archived=true where ref=? and username=?","HELP"+task,target);
            }
        }
        db.run("update work_order set version=version+1 where id=?",id);
        db.run("insert into order_event(order_id,actor,action,note) values(?,?,?,?)",id,actor,action,target+" · "+note);
    }
}
