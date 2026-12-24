package cn.opsbridge;

import java.time.*;
import java.sql.Timestamp;
import java.util.*;
import org.springframework.security.core.Authentication;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import static cn.opsbridge.Db.*;

@RestController
@RequestMapping("/api/v1/enterprise")
class EnterpriseApi {
    final Db db;
    final ServiceJobs jobs;
    EnterpriseApi(Db db,ServiceJobs jobs){this.db=db;this.jobs=jobs;}

    String role(String actor){
        return db.one("select role_code from staff where enabled=true and username=?",actor).get("role_code").toString();
    }

    @GetMapping
    Map<String,Object> view(Authentication a){
        String actor=a.getName(),role=role(actor);
        boolean admin=role.equals("ADMIN");
        var result=new HashMap<String,Object>();
        if(admin){
            result.put("changes",db.rows("select * from config_revision order by id desc limit 100"));
            result.put("events",db.rows("select id,target,event_key,state,tries,receipt,last_error,created_at from bridge_outbox order by case when state='待人工补发' then 0 else 1 end,id desc limit 100"));
            result.put("modes",db.rows("select * from connector_mode"));
        }
        if(Set.of("CHIEF","LEAD","ADMIN").contains(role)){
            result.put("assets",db.rows("""
             select d.* from device d join staff s on d.site_code=s.site_code and (s.area_scope='*' or s.area_scope=d.area)
             where s.username=? order by d.code""",actor));
            result.put("history",db.rows("""
             select r.subject,r.after_value,r.actor,r.changed_at from config_revision r join device d on d.code=r.subject
             join staff s on s.site_code=d.site_code and (s.area_scope='*' or s.area_scope=d.area)
             where s.username=? and r.kind in ('设备','保养计划') order by r.id desc limit 500""",actor));
            result.put("timers",db.rows("""
             select w.no,w.status,w.created_at,w.accepted_at,w.submitted_at,w.resolved_at from work_order w
             join device d on w.device_code=d.code join staff s on d.site_code=s.site_code and (s.area_scope='*' or s.area_scope=d.area)
             where s.username=? and w.order_type='FAULT' order by w.id desc limit 200""",actor));
        }
        return result;
    }

    @PostMapping("/scope") @Transactional
    void grant(Authentication a,@RequestBody Map<String,Object> b){
        String actor=a.getName(),user=text(b,"username");
        allow(role(actor).equals("ADMIN")&&!user.equalsIgnoreCase(actor));
        String site=text(b,"site"),area=text(b,"area"),wh=text(b,"warehouse");
        boolean price=Boolean.TRUE.equals(b.get("price")),multi=Boolean.TRUE.equals(b.get("multi"));
        OrganizationApi.validateScope(site,area,wh,multi);
        var prev=OrganizationApi.lock(db,user);
        if(b.containsKey("version"))require(prev.get("auth_version").equals(positive(b,"version")),"授权已变化，请刷新后重试");
        require(!price || Set.of("CHIEF","STORE").contains(prev.get("role_code")),"价格仅可授予主管和仓管员");
        int minutes=b.get("minutes") instanceof Integer i?i:0;
        require(minutes>=0&&minutes<=480,"授权时间限 0 至 480 分钟");
        if(minutes>0)require("IMPLEMENTER".equals(prev.get("role_code"))&&wh.equals("WH01")&&site.equals("MAIN")&&area.equals("*")&&!multi,"临时实施权限仅适用于默认园区和主仓");
        Timestamp until=minutes==0?null:Timestamp.from(Instant.now().plusSeconds(minutes*60L));
        String extra=multi?(site.equals("MAIN")?"EAST":"MAIN"):null;
        db.run("update staff set post_id=null,site_code=?,area_scope=?,extra_site=?,warehouse_scope=?,price_access=?,import_until=?,auth_version=auth_version+1 where username=?",site,area,extra,wh,price,until,user);
        change("岗位授权",user,prev.toString(),site+"/"+area+"/"+wh+" 其他园区 "+extra+" 价格 "+price+" 到期 "+until,actor);
    }

    @PostMapping("/switch") @Transactional
    void switchSite(Authentication a,@RequestBody Map<String,Object> b){
        String site=text(b,"site"),actor=a.getName();
        var old=db.one("select site_code,extra_site from staff where username=? for update",actor);
        allow(site.equals(old.get("extra_site")));
        db.run("update staff set site_code=?,extra_site=?,auth_version=auth_version+1 where username=?",site,old.get("site_code"),actor);
        change("切换园区",actor,old.get("site_code").toString(),site,actor);
    }

    @PostMapping("/assets") @Transactional
    void assets(Authentication a,@RequestBody Map<String,Object> b){
        String actor=a.getName(),code=text(b,"code"),action=text(b,"action");
        allow(role(actor).equals("CHIEF"));
        if(action.equals("采购登记")){
            var s=db.one("select site_code,area_scope from staff where username=?",actor);
            String area=text(b,"area");
            allow(Set.of("A区","B区","设备间").contains(area)&&("*".equals(s.get("area_scope"))||area.equals(s.get("area_scope"))));
            require(code.matches("[A-Za-z0-9_-]{1,50}"),"设备编码格式错误");
            db.run("insert into device(code,name,model,area,status,enabled_on,site_code,lifecycle) values(?,?,?,?,'停机',current_date,?,'待启用')",code,text(b,"name"),text(b,"model"),area,s.get("site_code"));
            change("设备",code,"未登记","待启用",actor);
            return;
        }
        allow(db.allowed(actor,code));
        var old=db.one("select lifecycle,next_due,cycle_days from device where code=? for update",code);
        String state=old.get("lifecycle").toString();
        require(!state.equals("已报废"),"报废设备只能查阅历史");
        if(action.equals("保养计划")){
            int days=positive(b,"days");
            require(days<=3650 && state.equals("已启用"),"请核对周期和设备状态");
            LocalDate due;
            try{due=LocalDate.parse(text(b,"date"));}catch(DateTimeException e){throw new IllegalArgumentException("日期无效");}
            db.run("update device set cycle_days=?,next_due=? where code=?",days,due,code);
            change("保养计划",code,old.toString(),due+" 每 "+days+" 天",actor);
        }else{
            require(Set.of("启用","停用","报废").contains(action),"动作无效");
            if(action.equals("报废"))require(db.rows("select id from work_order where device_code=? and status<>'已验收'",code).isEmpty(),"仍有未结工单");
            if(action.equals("启用"))require(!state.equals("已启用"),"已启用");
            if(action.equals("停用"))require(state.equals("已启用"),"未启用");
            db.run("update device set lifecycle=?,status=? where code=?","已"+action,action.equals("启用")?"运行":"停机",code);
            change("设备",code,state,"已"+action,actor);
        }
    }

    @PostMapping("/mode") @Transactional
    void mode(Authentication a,@RequestBody Map<String,Object> b){
        allow(role(a.getName()).equals("ADMIN"));
        String target=text(b,"target"),mode=text(b,"mode");
        require(Set.of("断连","正常","回执丢失").contains(mode),"不支持的模拟模式");
        var old=db.one("select mode from connector_mode where target=? for update",target);
        db.run("update connector_mode set mode=? where target=?",mode,target);
        change("模拟接口",target,old.get("mode").toString(),mode,a.getName());
    }
    @GetMapping("/diagnostics/{id}")
    Map<String,Object> diagnostics(Authentication a,@PathVariable String id){
        allow(role(a.getName()).equals("ADMIN"));
        require(id.matches("[a-f0-9-]{36}"),"请填写有效请求编号");
        return Map.of("audit",db.rows("select actor,route,status,created_at from audit_log where request_id=?",id),
            "changes",db.rows("select kind,subject,before_value,after_value,actor,changed_at from config_revision where request_id=?",id));
    }

    @PostMapping("/retry") @Transactional
    void retry(Authentication a,@RequestBody Map<String,Object> b){
        allow(role(a.getName()).equals("ADMIN"));
        int id=positive(b,"id");
        require(db.jdbc.update("update bridge_outbox set state='待发送',failures=0 where id=? and state='待人工补发'",id)==1,"该事件不在人工补发队列");
        change("人工补发",String.valueOf(id),"待人工补发","待发送",a.getName());
    }

    @PostMapping("/run")
    void run(Authentication a){
        String role=role(a.getName());
        allow(role.equals("ADMIN")||role.equals("CHIEF"));
        if(role.equals("ADMIN"))jobs.send();else jobs.scan(a.getName());
    }
    void change(String kind,String subject,String before,String after,String actor){
        var request=RequestContextHolder.getRequestAttributes();
        Object trace=request==null?null:request.getAttribute("requestId",RequestAttributes.SCOPE_REQUEST);
        db.run("insert into config_revision(kind,subject,before_value,after_value,actor,request_id) values(?,?,?,?,?,?)",kind,subject,before,after,actor,trace);
    }
}
