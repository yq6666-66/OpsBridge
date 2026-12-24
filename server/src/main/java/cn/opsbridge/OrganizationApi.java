package cn.opsbridge;

import java.util.*;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import static cn.opsbridge.Db.*;

/** A post binds an existing business role to a concrete, reusable access scope.
 *  Changing one employee must never silently change all members of a post. */
@RestController
@RequestMapping("/api/v1/enterprise/organization")
class OrganizationApi {
    private static final Set<String> ROLES = Set.of(
        "PATROL","TECH","CHIEF","QA","STORE","IMPLEMENTER","SUMMARY","LEAD");
    private final Db db;
    private final EnterpriseApi enterprise;

    OrganizationApi(Db db, EnterpriseApi enterprise) {
        this.db = db;
        this.enterprise = enterprise;
    }

    private String admin(Authentication auth) {
        String actor = auth.getName();
        allow("ADMIN".equals(enterprise.role(actor)));
        return actor;
    }

    private String name(Map<String,Object> body,String field) {
        String name = text(body,field);
        require(name.length() <= 50 && name.chars().noneMatch(Character::isISOControl),"名称限 50 字，不能包含控制字符");
        return name;
    }

    @GetMapping
    @Transactional(readOnly=true)
    Map<String,Object> directory(Authentication auth) {
        admin(auth);
        return Map.of(
            "departments",db.jdbc.queryForList(
                "select name from org_department union select department from staff order by 1",String.class),
            "posts",db.rows("select * from org_post order by department,name"),
            "staff",db.rows("""
                select username,name,department,role_code,site_code,area_scope,warehouse_scope,
                       extra_site,price_access,enabled,post_id,auth_version,import_until
                from staff where role_code<>'ADMIN' order by department,username"""));
    }

    @PostMapping("/departments")
    @Transactional
    void department(Authentication auth,@RequestBody Map<String,Object> body) {
        String actor = admin(auth), department = name(body,"department");
        require(db.rows("select username from staff where department=? limit 1",department).isEmpty(),"该部门已存在");
        db.run("insert into org_department(name) values(?)",department);
        enterprise.change("新增部门",department,"未登记",department,actor);
    }

    static void validateScope(String site,String area,String warehouse,boolean multi) {
        require(Set.of("MAIN","EAST").contains(site) && Set.of("*","A区","B区","设备间").contains(area)
            && Set.of("*","WH01","WH02","WH03","NONE").contains(warehouse),"授权范围无效");
        if (!multi && !Set.of("*","NONE").contains(warehouse))
            require(site.equals("EAST")==warehouse.equals("WH03"),"仓库不属于授权园区");
    }

    @PostMapping("/posts")
    @Transactional
    void createPost(Authentication auth,@RequestBody Map<String,Object> body) {
        String actor = admin(auth), department = name(body,"department"), post = name(body,"name");
        String role = text(body,"role"), site = text(body,"site"), area = text(body,"area"), wh = text(body,"warehouse");
        boolean price = Boolean.TRUE.equals(body.get("price")), multi = Boolean.TRUE.equals(body.get("multi"));
        allow(ROLES.contains(role));
        validateScope(site,area,wh,multi);
        require(!price || Set.of("CHIEF","STORE").contains(role),"价格仅可授予主管和仓管员");
        if ("IMPLEMENTER".equals(role)) require(!multi && site.equals("MAIN") && "*".equals(area)
                && wh.equals("WH01"),"实施岗位仅限默认园区和主仓，临时导入须另行授权");
        if (db.rows("select name from org_department where name=?",department).isEmpty()) {
            require(!db.rows("select username from staff where department=? limit 1",department).isEmpty(),"请先登记部门");
            db.run("insert into org_department(name) values(?) on duplicate key update name=name",department);
        }
        String extra = multi ? (site.equals("MAIN") ? "EAST" : "MAIN") : null;
        long id = db.insert("""
            insert into org_post(department,name,role_code,site_code,area_scope,warehouse_scope,extra_site,price_access)
            values(?,?,?,?,?,?,?,?)""",department,post,role,site,area,wh,extra,price);
        enterprise.change("新增岗位",post,"未登记",db.one("select * from org_post where id=?",id).toString(),actor);
    }

    // Keep the result actionable. Only tasks and not-yet-accepted orders can be
    // rerouted here. Work already performed retains the accountable operator.
    private List<Map<String,Object>> outstanding(String user) {
        var items = db.rows("""
            select 'TASK' as kind,id,device_code,period as reference_code,status from inspection_task
            where assignee=? and status='待巡检' order by id""",user);
        items.addAll(db.rows("""
            select 'ORDER' as kind,id,device_code,no as reference_code,status from work_order
            where assignee=? and status<>'已验收' order by id""",user));
        items.addAll(db.rows("""
            select 'REPORT' as kind,id,device_code,no as reference_code,status from work_order
            where reporter=? and status in ('待审核','待复审','待补充') order by id""",user));
        items.addAll(db.rows("""
            select 'COUNT' as kind,id,part_code as device_code,warehouse as reference_code,status
            from stock_take where actor=? and status in ('待录入','待复核') order by id""",user));
        items.addAll(db.rows("""
            select 'HELP' as kind,h.id,w.device_code,w.no as reference_code,h.state as status
            from order_helper h join work_order w on w.id=h.order_id
            where h.helper=? and h.state='待协作' order by h.id""",user));
        return items;
    }

    @GetMapping("/pending")
    List<Map<String,Object>> pending(Authentication auth,@RequestParam String username) {
        admin(auth);
        return outstanding(username);
    }

    static Map<String,Object> lock(Db db,String username) {
        var old = db.one("""
            select username,role_code,department,post_id,auth_version,site_code,area_scope,
                   warehouse_scope,extra_site,price_access,import_until from staff where username=? for update""",username);
        allow(username.equals(old.get("username")) && !"ADMIN".equals(old.get("role_code")));
        return old;
    }

    @PostMapping("/assign")
    @Transactional
    void assign(Authentication auth,@RequestBody Map<String,Object> body) {
        String actor = admin(auth), user = text(body,"username");
        allow(!actor.equalsIgnoreCase(user));
        var old = lock(db,user);
        require(old.get("auth_version").equals(positive(body,"version")),"该员工授权已变化，请刷新后重试");
        var post = db.one("select * from org_post where id=?",positive(body,"postId"));
        allow(ROLES.contains(post.get("role_code")));
        boolean roleChanged = !old.get("role_code").equals(post.get("role_code"));
        if (roleChanged || !old.get("site_code").equals(post.get("site_code"))
                || !old.get("area_scope").equals(post.get("area_scope"))
                || !old.get("warehouse_scope").equals(post.get("warehouse_scope")))
            require(outstanding(user).isEmpty(),"请先交接待巡检、待接单任务并结清其余在办单据");
        if (roleChanged)
            db.run("update inbox set archived=true,done=true where username=? and archived=false",user);
        db.run("""
            update staff set post_id=?,department=?,role_code=?,site_code=?,area_scope=?,warehouse_scope=?,
                extra_site=?,price_access=?,import_until=null,auth_version=auth_version+1 where username=?""",
            post.get("id"),post.get("department"),post.get("role_code"),post.get("site_code"),post.get("area_scope"),
            post.get("warehouse_scope"),post.get("extra_site"),post.get("price_access"),user);
        enterprise.change("岗位调整",user,old.toString(),lock(db,user).toString(),actor);
    }

    @PostMapping("/handover")
    @Transactional
    void handover(Authentication auth,@RequestBody Map<String,Object> body) {
        String actor = admin(auth), from = text(body,"username"), to = text(body,"to"), kind = text(body,"kind");
        int id = positive(body,"id");
        require(!from.equalsIgnoreCase(to) && Set.of("TASK","ORDER").contains(kind),"请选择可交接的任务与其他接手人");
        // Fixed order for simultaneous handovers in opposite directions.
        var staff = db.rows("""
            select username,role_code,enabled,site_code,area_scope from staff
            where username in (?,?) order by username for update""",from,to);
        var receiver = staff.stream().filter(r->to.equals(r.get("username"))).findFirst();
        boolean task = kind.equals("TASK");
        allow(staff.size()==2 && receiver.isPresent() && Boolean.TRUE.equals(receiver.get().get("enabled"))
            && (task?"PATROL":"TECH").equals(receiver.get().get("role_code")));
        var current = db.one(task
            ? "select device_code,assignee,status,period as ref from inspection_task where id=? for update"
            : "select device_code,assignee,status,no as ref from work_order where id=? for update",id);
        String device = current.get("device_code").toString();
        require(from.equals(current.get("assignee")) && (task?"待巡检":"待接单").equals(current.get("status")),
            "任务状态或经办人已改变，请刷新");
        allow(db.allowed(to,device));
        String reference = task ? "TASK"+device+current.get("ref") : "WO"+id;
        if (task) {
            db.run("update inspection_task set assignee=? where id=?",to,id);
        } else {
            db.run("update work_order set assignee=?,version=version+1 where id=?",to,id);
            db.run("insert into order_event(order_id,actor,action,note) values(?,?,'岗位交接',?)",id,actor,from+" → "+to);
        }
        db.finish(reference);
        db.notify(to,task ? "待巡检 · "+device+" · "+current.get("ref") : "待接单 · "+current.get("ref"),
            task ? null : (long)id,reference);
        if (task) db.run("update inbox set device_code=? where ref=?",device,reference);
        enterprise.change("岗位交接",kind+"-"+id,from,to,actor);
    }
}
