package cn.opsbridge;

import java.util.*;
import java.sql.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
class Db {
    final JdbcTemplate jdbc;
    Db(JdbcTemplate jdbc){this.jdbc=jdbc;}
    boolean allowed(String actor,String deviceCode){
        return !rows("select d.code from device d join staff s on d.site_code=s.site_code and (s.area_scope='*' or d.area=s.area_scope) where s.enabled=true and s.username=? and d.code=?",actor,deviceCode).isEmpty();
    }
    boolean canPrice(String actor){
        return !rows("select username from staff where username=? and enabled=true and price_access=true and role_code in ('CHIEF','STORE')",actor).isEmpty();
    }
    boolean warehouse(String actor,String code){
        if("WH03".equals(code))return !rows("select username from staff where username=? and enabled=true and site_code='EAST' and warehouse_scope in ('*','WH03')",actor).isEmpty();
        if(!Set.of("WH01","WH02").contains(code))return false;
        return !rows("select username from staff where username=? and enabled=true and site_code='MAIN' and (warehouse_scope='*' or warehouse_scope=?)",actor,code).isEmpty();
    }
    List<String> warehouses(String actor){
        return List.of("WH01","WH02","WH03").stream().filter(wh->warehouse(actor,wh)).toList();
    }
    String receiverFor(String role,String exclude,String device){
        return one("select username from staff s join device d on d.site_code=s.site_code and (s.area_scope='*' or s.area_scope=d.area) where s.role_code=? and s.enabled=true and s.username<>? and d.code=? order by username limit 1",role,exclude,device).get("username").toString();
    }
    String materialsReceiver(String role,String exclude,String device,String warehouse){
        return one("""
            select username from staff s join device d on d.site_code=s.site_code and (s.area_scope='*' or s.area_scope=d.area)
            where s.role_code=? and s.enabled=true and s.username<>? and d.code=? and s.warehouse_scope in ('*',?) order by username limit 1""",role,exclude,device,warehouse).get("username").toString();
    }
    static void require(boolean ok,String msg){
        if(!ok) throw new ResponseStatusException(HttpStatus.CONFLICT,msg);
    }
    static void allow(boolean ok){
        if(!ok) throw new ResponseStatusException(HttpStatus.FORBIDDEN,"当前岗位不能办理此操作");
    }
    static String text(Map<String,?> body,String key){
        if(!(body.get(key) instanceof String s) || s.isBlank() || s.length()>800)
            throw new IllegalArgumentException("请检查必填项 "+key);
        return s.trim();
    }
    static int positive(Map<String,?> body,String key){
        if(body.get(key) instanceof Integer n && n>0 && n<=100000000)return n;
        throw new IllegalArgumentException(key+" 应为正整数");
    }
    void run(String sql,Object...args){jdbc.update(sql,args);}
    long insert(String sql,Object...args){
        var k=new GeneratedKeyHolder();
        jdbc.update(conn->{
            var s=conn.prepareStatement(sql,new String[]{"id"});
            for(int i=0;i<args.length;i++)s.setObject(i+1,args[i]);
            return s;
        },k);
        return Objects.requireNonNull(k.getKey()).longValue();
    }
    List<Map<String,Object>> rows(String sql,Object...args){
        var records=jdbc.queryForList(sql,args);
        for(var row:records) row.replaceAll((key,v)->v instanceof Timestamp t?t.toInstant().toString():v);
        return records;
    }
    Map<String,Object> one(String sql,Object...args){
        var r=rows(sql,args);
        require(r.size()==1,"记录不存在或已更改，请刷新");
        return r.getFirst();
    }
    String receiver(String role,String exclude){
        var list=rows("select username from staff where role_code=? and enabled=true and username<>? order by username limit 1",role,exclude);
        require(!list.isEmpty(),"缺少可接手的员工，请管理员核对岗位和账号");
        return (String)list.getFirst().get("username");
    }
    void notify(String name,String title,Long orderId,String ref){
        String device=orderId==null?null:(String)one("select device_code from work_order where id=?",orderId).get("device_code");
        long message=insert("insert into inbox(username,title,order_id,ref,device_code) values(?,?,?,?,?)",name,title,orderId,ref,device);
        enqueue("WECOM","MSG-"+message,name+" · "+title);
    }
    void enqueue(String target,String key,String payload){
        run("insert into bridge_outbox(target,event_key,payload) values(?,?,?)",target,key,payload);
    }
    void finish(String ref){run("update inbox set done=true where ref=? and done=false",ref);}
}
