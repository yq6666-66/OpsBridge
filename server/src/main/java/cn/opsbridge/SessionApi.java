package cn.opsbridge;

import java.util.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
class SessionApi {
    final JdbcTemplate db;
    final PasswordEncoder encoder;
    @Value("${ops.demo}") boolean demo;
    SessionApi(JdbcTemplate db,PasswordEncoder encoder){this.db=db;this.encoder=encoder;}

    @GetMapping("/session")
    Map<String,Object> session(Authentication a,CsrfToken token){
        var response=new HashMap<String,Object>();
        response.put("csrf",token.getToken());
        response.put("demo",demo);
        response.put("user",a==null?null:db.queryForMap(
            "select username,name,role_code as `role`,must_change as mustChange from staff where username=?",a.getName()));
        return response;
    }

    record NewEmployee(String username,String name,String role,String department,String password){}

    @PostMapping("/users")
    @org.springframework.security.access.prepost.PreAuthorize("hasRole('ADMIN')")
    public void create(@RequestBody NewEmployee user){
        if(demo || user.username()==null || !user.username().matches("[a-z][a-z0-9_-]{2,31}")
            || user.role()==null || !Set.of("CHIEF","TECH","PATROL","STORE","QA","LEAD","SUMMARY","IMPLEMENTER").contains(user.role())
            || user.name()==null || user.name().isBlank() || user.name().length()>60
            || user.department()==null || user.department().isBlank() || user.department().length()>50
            || user.password()==null || user.password().isBlank() || user.password().length()<12
            || user.password().getBytes(java.nio.charset.StandardCharsets.UTF_8).length>72){
            throw new IllegalArgumentException("核对账号、部门和岗位。初始口令至少 12 位，最多 72 字节");
        }
        db.update("insert into staff(username,name,role_code,department,password_hash,must_change) values(?,?,?,?,?,true)",
            user.username(),user.name().trim(),user.role(),user.department().trim(),encoder.encode(user.password()));
        if("STORE".equals(user.role()))db.update("update staff set price_access=true where username=?",user.username());
    }

    record Password(String current,String replacement){}
    @PostMapping("/password")
    void change(Authentication a,@RequestBody Password body,HttpServletRequest request) {
        String hash=db.queryForObject("select password_hash from staff where username=?",String.class,a.getName());
        if(demo || body.current()==null || !encoder.matches(body.current(),hash) || body.replacement()==null
                || body.replacement().length()<12 || body.replacement().getBytes(java.nio.charset.StandardCharsets.UTF_8).length>72
                || body.replacement().isBlank() || body.current().equals(body.replacement())) throw new IllegalArgumentException("核对原密码，新密码至少 12 位，最多 72 字节");
        db.update("update staff set password_hash=?, must_change=false, auth_version=auth_version+1 where username=? and password_hash=?",
            encoder.encode(body.replacement()),a.getName(),hash);
        request.getSession().invalidate();
    }
}
