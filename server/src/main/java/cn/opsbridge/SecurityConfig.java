package cn.opsbridge;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.*;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.*;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.filter.OncePerRequestFilter;

@Configuration
class SecurityConfig {
    private final JdbcTemplate db;
    private final Map<String,Long> failures = new ConcurrentHashMap<>();
    @Value("${ops.demo}") boolean demo;
    @Value("${ops.monitoring:false}") boolean monitoring;
    @Value("${management.server.port:0}") int managementPort;
    @Value("${server.port}") int appPort;

    SecurityConfig(JdbcTemplate db) { this.db=db; }

    @Bean PasswordEncoder encoder(){ return new BCryptPasswordEncoder(); }

    @Bean UserDetailsService users(){
        return name -> db.query("select * from staff where username=?", (rs,i) ->
            User.withUsername(rs.getString("username"))
                .password(rs.getString("password_hash"))
                .authorities("ROLE_"+rs.getString("role_code"),"AUTH_"+rs.getInt("auth_version"))
                .disabled(!rs.getBoolean("enabled")).build(),name)
            .stream().findFirst().orElseThrow(()->new UsernameNotFoundException("未知账号"));
    }

    static void error(HttpServletResponse r,int status,String message) throws IOException {
        r.setStatus(status);
        r.setContentType("application/json;charset=UTF-8");
        r.getWriter().write("{\"code\":\"ACCESS_DENIED\",\"message\":\""+message+"\"}");
    }

    @Bean SecurityFilterChain security(HttpSecurity http) throws Exception {
        return http.authorizeHttpRequests(a -> a
                .requestMatchers(q -> monitoring && managementPort!=appPort && q.getLocalPort()==managementPort
                        && "/actuator/prometheus".equals(q.getRequestURI())).permitAll()
                .requestMatchers("/api/v1/session","/api/v1/login","/actuator/health","/error","/","/index.html","/assets/**","/favicon.svg").permitAll()
                .requestMatchers("/api/v1/**").authenticated()
                .anyRequest().hasRole("ADMIN"))
            .requestCache(c -> c.disable())
            .exceptionHandling(c -> c.authenticationEntryPoint((q,r,e)->error(r,401,"请重新登录"))
                .accessDeniedHandler((q,r,e)->error(r,403,"无权操作或会话已过期")))
            .formLogin(f -> f.loginProcessingUrl("/api/v1/login")
                .successHandler((q,r,a)->{failures.remove(q.getRemoteAddr()); r.setStatus(204);})
                .failureHandler((q,r,e)->{
                    failures.compute(q.getRemoteAddr(),(k,t)->Math.max(System.currentTimeMillis(),t==null?0:t)+12000);
                    error(r,401,"账号或密码错误，或账号不可用");
                }))
            .logout(l -> l.logoutUrl("/api/v1/logout").logoutSuccessHandler((q,r,a)->r.setStatus(204)))
            .addFilterBefore(new OncePerRequestFilter(){
                @Override protected void doFilterInternal(HttpServletRequest q,HttpServletResponse r,FilterChain c)
                        throws IOException, ServletException {
                    String path=q.getRequestURI();
                    if(!path.startsWith("/api/")){c.doFilter(q,r);return;}
                    String rid=UUID.randomUUID().toString();
                    q.setAttribute("requestId",rid);
                    r.setHeader("X-Request-Id",rid);
                    Authentication a=SecurityContextHolder.getContext().getAuthentication();
                    String actor=a==null?"anonymous":a.getName();
                    try {
                        if(path.endsWith("/login") && failures.getOrDefault(q.getRemoteAddr(),0L)>System.currentTimeMillis()+48000){
                            error(r,429,"尝试过于频繁，请稍后再试");return;
                        }
                        if(a!=null){
                            var active=db.queryForList("select auth_version,must_change from staff where username=? and enabled=true",actor);
                            if(active.isEmpty() || a.getAuthorities().stream().noneMatch(g->g.getAuthority().equals("AUTH_"+active.getFirst().get("auth_version")))){
                                if(q.getSession(false)!=null) q.getSession(false).invalidate();
                                SecurityContextHolder.clearContext();
                                error(r,401,"账号权限已更改，请重新登录");return;
                            }
                            if(Boolean.TRUE.equals(active.getFirst().get("must_change")) &&
                                !Set.of("/api/v1/session","/api/v1/password").contains(path)){
                                error(r,403,"请先更新初始密码");return;
                            }
                        }
                        c.doFilter(q,r);
                    } finally {
                        if(!q.getMethod().equals("GET") || r.getStatus()>=400){
                            db.update("insert into audit_log(actor,request_id,route,status) values(?,?,?,?)",
                                actor,rid,path.substring(0,Math.min(200,path.length())),r.getStatus());
                        }
                    }
                }
            },UsernamePasswordAuthenticationFilter.class).build();
    }
}
