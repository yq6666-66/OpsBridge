package cn.opsbridge;

import java.time.*;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@org.springframework.core.annotation.Order(1)
@Component
class Bootstrap implements ApplicationRunner {
    final JdbcTemplate db;
    final PasswordEncoder encoder;
    @Value("${ops.bootstrap}") String initialPassword;
    @Value("${ops.demo}") boolean demo;
    @Value("${ops.seed}") boolean seed;
    @Value("${server.address}") String bind;
    Bootstrap(JdbcTemplate db,PasswordEncoder encoder){this.db=db;this.encoder=encoder;}

    private void eastDemo(String hash){
        for(String[] u:List.of(new String[]{"eaststore","刘欣","STORE"},new String[]{"easttech","吴江","TECH"},new String[]{"eastpatrol","白杨","PATROL"},new String[]{"eastqa","孙梅","QA"})){
            db.update("""
                insert into staff(username,name,role_code,department,password_hash,must_change,site_code,warehouse_scope)
                select ?,?,?,'东园区',?,false,'EAST','WH03' where not exists(select 1 from staff where username=?)
                """,u[0],u[1],u[2],hash,u[0]);
        }
    }

    @Override @Transactional
    public void run(ApplicationArguments args){
        if(demo && !bind.equals("127.0.0.1")) throw new IllegalStateException("演示模式只允许本机回环地址");
        var hashes=db.queryForList("select password_hash from staff where username='admin'",String.class);
        if(!hashes.isEmpty()){
            if(demo!=encoder.matches("local-demo",hashes.getFirst())) throw new IllegalStateException("请为演示模式和正式模式使用独立数据库");
            if(demo) eastDemo(hashes.getFirst());
            return;
        }
        if(!demo && (initialPassword.isBlank() || initialPassword.length()<12))
            throw new IllegalStateException("请设置 OPS_BOOTSTRAP，长度至少 12 位");
        String hash=encoder.encode(demo?"local-demo":initialPassword);
        for(String row:List.of("admin 陈宁 ADMIN 信息中心","chief 林致远 CHIEF 设备运维部",
            "setup 刘晓 IMPLEMENTER 实施组","lead 罗远 LEAD 运维中心","east 唐雨 CHIEF 东园区","summary 胡彦 SUMMARY 运营分析","chief2 贺瑾 CHIEF 设备运维部","patrol 许嘉 PATROL 场馆运营部","tech 周航 TECH 设备运维部",
            "tech2 王磊 TECH 设备运维部","store 赵青 STORE 物资部","qa 苏晴 QA 质量部")){
            var u=row.split(" ");
            if(demo || u[0].equals("admin"))
                db.update("insert into staff(username,name,role_code,department,password_hash,must_change) values(?,?,?,?,?,?)",
                    u[0],u[1],u[2],u[3],hash,!demo);
        }
        for(String c:List.of("机械故障","电气故障","管路渗漏","运行异常","其他"))
            db.update("insert into category values(?,true)",c);
        if(!demo)return;
        db.update("update staff set warehouse_scope='*' where username in ('chief','chief2','store')");
        db.update("update staff set price_access=true where username in ('store','chief')");
        db.update("update staff set extra_site='EAST' where username in ('chief','lead','qa','tech2','patrol')");
        db.update("update staff set site_code='EAST' where username='east'");
        db.update("update staff set area_scope='A区' where username='chief2'");
        eastDemo(hash);
        db.update("update staff set warehouse_scope='WH03' where username='east'");
        db.update("update staff set warehouse_scope='*' where username='tech'");
        if(!seed)return;
        LocalDate today=LocalDate.now(ZoneId.of("Asia/Shanghai"));
        for(String line:List.of("P-01 循环水泵 CP-380 A区 运行","T-02 恒温机组 HT-200 A区 检修",
                "A-03 增氧风机 AB-90 B区 运行","F-04 砂缸过滤器 SF-800 设备间 运行",
                "L-05 水位传感器 LS-01 B区 运行","E-06 配电柜 XL-21 设备间 运行",
                "P-02 备用循环泵 CP-380 A区 停机","UV-01 紫外杀菌器 UV-80 B区 运行")){
            var c=line.split(" ");
            db.update("insert into device(code,name,model,area,status,enabled_on) values(?,?,?,?,?,?)",c[0],c[1],c[2],c[3],c[4],today.minusMonths(9));
        }
        db.update("insert into device(code,name,model,area,status,enabled_on,site_code) values('EAST-01','东园区循环泵','CP-380','A区','运行',?,'EAST')",today);
        for(String line:List.of("SP-001 机械密封圈 密封件 DN50 3 2 10","SP-002 深沟球轴承 轴承 6205 1 0 15",
            "SP-003 滤芯 过滤件 PP-20 12 4 38","SP-004 接触器 电器件 CJX2 4 4 68")){
            var p=line.split(" ");
            db.update("insert into part values(?,?,?,?,'件')",p[0],p[1],p[2],p[3]);
            db.update("insert into stock values(?,'A01',?,?)",p[0],Integer.parseInt(p[4]),Integer.parseInt(p[5]));
            db.update("insert into stock_ledger(voucher,part_code,bin,delta,price,kind,actor) values(?,?,'A01',?,?,'OPENING','admin')",
                "QC-"+p[0],p[0],Integer.parseInt(p[4]),Integer.parseInt(p[6]));
        }
        int i=0;
        for(String row:List.of("F-04 过滤器压差持续偏高 待审核","T-02 恒温机组出水温度波动 维修中",
                "A-03 增氧风机底座振动 待派单","L-05 水位读数间歇跳变 待验收","UV-01 杀菌灯运行指示异常 待审核",
                "E-06 配电柜散热风扇异响 待接单")){
            var c=row.split(" "); i++;
            long oid=new Db(db).insert("insert into work_order(no,device_code,description,category,status,reporter,assignee) values(?,?,?,'运行异常',?,'patrol',?)",
               "WO-DEMO-00"+i,c[0],c[1],c[2],List.of(2,4,6).contains(i)?"tech":null);
            db.update("insert into order_event(order_id,actor,action,note) values(?,'patrol','演示快照',?)",oid,"模拟起始状态 · "+c[2]);
            db.update("insert into inbox(username,title,order_id,ref) values(?,?,?,?)",
                switch(i){case 2,6->"tech";case 4->"qa";default->"chief";},c[2]+" · "+c[1],oid,"WO"+oid);
        }
        for(String d:List.of("P-01","A-03","F-04")){
            db.update("insert into inspection_task(device_code,assignee,period) values(?,'patrol',?)",d,today.toString());
            db.update("insert into inbox(username,title,ref,device_code) values('patrol',?,?,?)","待巡检 · "+d,"TASK"+d+today,d);
        }
    }
}
