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
        run("insert into inbox(username,title,order_id,ref) values(?,?,?,?)",name,title,orderId,ref);
    }
    void finish(String ref){run("update inbox set done=true where ref=? and done=false",ref);}
}
