package cn.opsbridge;

import java.time.*;
import java.util.*;
import org.springframework.stereotype.Service;
import static cn.opsbridge.Db.*;

@Service
class WorkOrders {
    final Db db;
    private final org.springframework.beans.factory.ObjectProvider<StockService> stock;
    WorkOrders(Db db,org.springframework.beans.factory.ObjectProvider<StockService> stock){this.db=db;this.stock=stock;}

    String assign(Map<String,Object> input,String role){
        String name=text(input,"assignee");
        db.one("select username from staff where username=? and role_code=? and enabled=true",name,role);
        return name;
    }

    String schedule(String role,Map<String,Object> input){
        allow(role.equals("CHIEF"));
        String device=text(input,"deviceCode"), person=assign(input,"PATROL");
        allow(db.allowed(person,device));
        String date=text(input,"period");
        try{LocalDate.parse(date);}catch(java.time.DateTimeException e){throw new IllegalArgumentException("请填写有效巡检日期");}
        db.one("select code from device where code=? and status<>'停机' and lifecycle='已启用' for update",device);
        var prev=db.rows("select id,assignee from inspection_task where device_code=? and period=?",device,date);
        if(!prev.isEmpty()){
            require(person.equals(prev.getFirst().get("assignee")),"该设备本期已有任务");
            return prev.getFirst().get("id").toString();
        }
        long id=db.insert("insert into inspection_task(device_code,period,assignee) values(?,?,?)",device,date,person);
        db.notify(person,"待巡检 · "+device+" · "+date,null,"TASK"+device+date);
        db.run("update inbox set device_code=? where ref=?",device,"TASK"+device+date);
        return Long.toString(id);
    }

    @org.springframework.transaction.annotation.Transactional
    String inspect(String actor,String role,long id,Map<String,Object> input){
        allow(role.equals("PATROL"));
        if(input.get("alarmId")!=null){
            Object raw=input.get("alarmId");
            require((raw instanceof Integer || raw instanceof Long) && ((Number)raw).longValue()>0,
                    "告警编号无效");
            return jointInspection(actor,role,id,((Number)raw).longValue(),input);
        }
        var task=db.one("select * from inspection_task where id=? for update",id);
        allow(actor.equals(task.get("assignee")));
        allow(db.allowed(actor,(String)task.get("device_code")));
        require("待巡检".equals(task.get("status")),"任务已提交，请查看处理记录");
        String code=text(input,"deviceCode"), remark=text(input,"remark");
        require(code.equals(task.get("device_code")),"扫码设备与巡检任务不匹配");
        if(!(input.get("abnormal") instanceof Boolean abnormal))throw new IllegalArgumentException("请选择巡检结果");
        db.run("update inspection_task set status=?,remark=? where id=?",abnormal?"已报修":"正常",remark,id);
        db.finish("TASK"+code+task.get("period"));
        return abnormal?report(actor,role,input,id):"正常";
    }

    // Both entry points take the same locks in the same order. The source IDs, not
    // an approximate time or a matching device description, establish identity.
    private String jointInspection(String actor,String role,long taskId,long alarmId,Map<String,Object> input){
        String code=text(input,"deviceCode"), note=text(input,"remark");
        require(Boolean.TRUE.equals(input.get("abnormal")) && note.length()<=500,
                "请确认巡检异常并填写不超过 500 字的现场结论");
        var alarm=db.one("select * from monitor_alarm where id=? for update",alarmId);
        var task=db.one("select * from inspection_task where id=? for update",taskId);
        allow(actor.equals(task.get("assignee")) && db.allowed(actor,code));
        require(code.equals(task.get("device_code")),"扫码设备与巡检任务不匹配");
        String point=(String)alarm.get("point_code");
        String source=(String)db.one("select device_code from monitor_point where code=?",point).get("device_code");
        allow(db.allowed(actor,source));
        require(!db.rows("""
            select d.code from device d join device p on p.site_code=d.site_code and p.area=d.area
            where d.code=? and p.code=?
            """,code,source).isEmpty(),"故障设备不属于测点所在区域");
        require(alarm.get("acknowledged_ms")!=null,"请先确认告警");
        String conflict="巡检与告警已有不同处理记录，请人工核查原单";
        String linked=(String)alarm.get("order_no");
        require(alarm.get("checked_by")==null || linked!=null,conflict);
        boolean fresh="待巡检".equals(task.get("status"));
        require(fresh || "已报修".equals(task.get("status")),conflict);
        String previous=fresh?null:(String)db.one("select no from work_order where task_id=? for update",taskId).get("no");
        require(linked==null || previous==null || linked.equals(previous),conflict);
        String no=linked!=null?linked:previous;
        if(no==null)no=report(actor,role,input,taskId);
        var order=db.one("select id,reporter,device_code,task_id,order_type from work_order where no=? for update",no);
        allow(actor.equals(order.get("reporter")));
        require(code.equals(order.get("device_code")) && "FAULT".equals(order.get("order_type")),conflict);
        long id=((Number)order.get("id")).longValue();
        if(order.get("task_id")==null){
            db.run("update work_order set task_id=? where id=?",taskId,id);
            log(id,actor,"关联巡检","巡检 #"+taskId+" · "+note);
        }else require(((Number)order.get("task_id")).longValue()==taskId,conflict);
        if(fresh){
            db.run("update inspection_task set status='已报修',remark=? where id=?",note,taskId);
            db.finish("TASK"+code+task.get("period"));
        }
        if(linked==null){
            db.run("update monitor_alarm set checked_by=?,conclusion=?,order_no=? where id=?",actor,note,no,alarmId);
            log(id,actor,"关联告警",point+" #"+alarmId+" · "+note);
        }
        return no;
    }

    String report(String actor,String role,Map<String,Object> input,Long task){
        allow(role.equals("PATROL") || role.equals("CHIEF"));
        String code=text(input,"deviceCode"),category=text(input,"category");
        String desc=text(input,task==null?"description":"remark");
        allow(db.allowed(actor,code));
        db.one("select code from device where code=? and lifecycle='已启用' for update",code);
        String priority=String.valueOf(input.getOrDefault("priority","普通"));
        require(Set.of("普通","紧急").contains(priority),"优先级无效");
        var estimate=StockAccounting.money(input.getOrDefault("estimate",0));
        require(!db.rows("select name from category where name=? and enabled=true for update",category).isEmpty(),"分类已停用");
        String no="WO-"+LocalDate.now(ZoneId.of("Asia/Shanghai")).toString().replace("-","")+"-"+UUID.randomUUID().toString().substring(0,8).toUpperCase();
        var policy=db.one("select revision,review_limit from order_policy order by revision desc limit 1");
        long id=db.insert("""
            insert into work_order(no,device_code,description,category,status,reporter,task_id,priority,estimate,policy_version,policy_limit)
            values(?,?,?,?,'待审核',?,?,?,?,?,?)""",
            no,code,desc,category,actor,task,priority,estimate,policy.get("revision"),policy.get("review_limit"));
        log(id,actor,task==null?"人工报修":"巡检报修",desc);
        db.notify(db.receiverFor("CHIEF",actor,code),"待审核 · "+no,id,"WO"+id);
        return no;
    }

    private String independentReviewer(long id,String worker,String device){
        var eligible=db.rows("""
            select s.username from staff s join device d on d.site_code=s.site_code and (s.area_scope='*' or s.area_scope=d.area)
            where d.code=? and s.enabled=true and s.role_code='QA' and s.username<>?
            and not exists(select 1 from order_helper h where h.order_id=? and h.helper=s.username and h.state='已完成')
            order by s.username limit 1""",device,worker,id);
        require(!eligible.isEmpty(),"没有独立验收员，请核对岗位和设备授权");
        return eligible.getFirst().get("username").toString();
    }

    void log(long id,String actor,String action,String note){
        db.run("insert into order_event(order_id,actor,action,note) values(?,?,?,?)",id,actor,action,note);
    }

    String advance(String actor,String role,long id,Map<String,Object> input){
        var order=db.one("select * from work_order where id=? for update",id);
        require((int)order.get("version")==positive(input,"version"),"工单已更新，请刷新核对");
        String device=order.get("device_code").toString();
        allow(db.allowed(actor,device));
        String action=text(input,"action"),note=text(input,"note");
        String worker=(String)order.get("assignee"), reporter=(String)order.get("reporter");
        String status=(String)order.get("status"), next,recipient;
        switch(action){
            case "发起协作","提交协作","取消协作","催办" -> {
                CoordinationApi.coordinate(db,order,actor,role,input);
                return status;
            }
            case "退回补充","审核通过" -> {
                allow(role.equals("CHIEF") && !actor.equals(reporter));
                require(status.equals("待审核"),"当前不可审核");
                require(!reporter.equals("system")||action.equals("审核通过"),"计划保养请核对计划后审批");
                next=action.equals("审核通过")?"待派单":"待补充";
                recipient=next.equals("待补充")?reporter:actor;
                if(action.equals("审核通过")){
                    boolean extra="紧急".equals(order.get("priority")) || ((java.math.BigDecimal)order.get("estimate")).compareTo((java.math.BigDecimal)order.get("policy_limit"))>=0;
                    db.run("update work_order set first_reviewer=? where id=?",actor,id);
                    if(extra){ next="待复审";recipient=db.receiverFor("LEAD",actor,device);note+=" · 条件复审"; }
                }
            }
            case "复审通过","复审退回" -> {
                allow(role.equals("LEAD") && !actor.equals(reporter) && !actor.equals(order.get("first_reviewer")));
                require(status.equals("待复审") && positive(input,"round")==((Number)order.get("review_round")).intValue(),"复审轮次或步骤已变化");
                next=action.equals("复审通过")?"待派单":"待补充";
                recipient=next.equals("待补充")?reporter:db.receiverFor("CHIEF",reporter,device);
                note+=" · 第"+order.get("review_round")+"轮";
            }
            case "重新提交" -> {
                allow(actor.equals(reporter));
                require(status.equals("待补充"),"无需补充");
                String priority=String.valueOf(input.getOrDefault("priority",order.get("priority")));
                require(Set.of("普通","紧急").contains(priority),"优先级无效");
                db.run("update work_order set review_round=review_round+1,first_reviewer=null,priority=?,estimate=? where id=?",priority,StockAccounting.money(input.getOrDefault("estimate",order.get("estimate"))),id);
                next="待审核"; recipient=db.receiverFor("CHIEF",reporter,device);
            }
            case "派单","改派" -> {
                allow(role.equals("CHIEF"));
                require(status.equals(action.equals("派单")?"待派单":"待接单"),"仅可派发已审核或尚未接单的工单");
                db.one("select code from device where code=? and lifecycle='已启用' for update",device);
                String target=assign(input,"TECH");
                allow(db.allowed(target,device));
                require(!target.equals(worker),"请改派其他维修员");
                note=note+" · "+(worker==null?"":worker+" → ")+target;
                worker=target; next="待接单";recipient=worker;
            }
            case "接单","开始维修","提交完工" -> {
                allow(role.equals("TECH") && actor.equals(worker));
                String expected=switch(action){case "接单"->"待接单"; case "开始维修"->"已接单"; default->"维修中";};
                require(status.equals(expected),"请按接单、开始维修、提交完工的顺序操作");
                next=switch(action){case "接单"->"已接单";case "开始维修"->"维修中";default->"待验收";};
                if(next.equals("待验收")){
                    require(db.rows("select id from picking where order_id=? and status in ('待审批','待出库')",id).isEmpty(),"请先结清领料申请");
                    var outstanding=stock.getObject().pendingReferences(id);
                    require(outstanding.isEmpty(),"请先结清退料申请 "+String.join("、",outstanding));
                    require(db.rows("select id from order_helper where order_id=? and state='待协作'",id).isEmpty(),"请先完成或取消待协作任务");
                    recipient=independentReviewer(id,actor,device);
                }else recipient=worker;
            }
            case "验收通过","退回返修" -> {
                allow(role.equals("QA") && !actor.equals(worker));
                allow(db.rows("select id from order_helper where order_id=? and helper=? and state='已完成'",id,actor).isEmpty());
                require(status.equals("待验收"),"工单尚未提交验收");
                next=action.equals("验收通过")?"已验收":"维修中";
                recipient=worker;
            }
            default -> throw new IllegalArgumentException("未知工单操作");
        }
        db.run("update work_order set status=?,assignee=?,version=version+1 where id=?",next,worker,id);
        switch(action){
            case "接单" -> db.run("update work_order set accepted_at=coalesce(accepted_at,current_timestamp) where id=?",id);
            case "提交完工" -> db.run("update work_order set submitted_at=current_timestamp where id=?",id);
            case "验收通过" -> db.run("update work_order set resolved_at=current_timestamp where id=?",id);
            case "退回返修" -> db.run("update work_order set submitted_at=null where id=?",id);
        }
        log(id,actor,action,note);
        db.finish("WO"+id);
        if(Set.of("接单","提交完工","验收通过").contains(action))db.finish("SLA"+id);
        if(Set.of("改派","接单","开始维修","提交完工").contains(action)){
            db.finish("URGE"+id);
            db.run("update work_order set last_urged=null where id=?",id);
        }
        if(!next.equals("已验收"))db.notify(recipient,next+" · "+order.get("no"),id,"WO"+id);
        return next;
    }
}
