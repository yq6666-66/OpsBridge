package cn.opsbridge;

import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
@Transactional
class CoordinationAcceptanceTest {
    @Autowired Db db;
    @Autowired WorkOrders orders;
    @Autowired CoordinationApi api;
    @Autowired OperationsApi ops;
    final TestingAuthenticationToken admin=new TestingAuthenticationToken("admin",null);
    final TestingAuthenticationToken tech2=new TestingAuthenticationToken("tech2",null);

    private long report(String priority){
        String no=orders.report("patrol","PATROL",Map.of("deviceCode","P-01","category","其他","priority",priority,
            "estimate",800,"description","复审版本验收"),null);
        return ((Number)db.one("select id from work_order where no=?",no).get("id")).longValue();
    }

    private String approve(long id,int version){
        return orders.advance("chief","CHIEF",id,Map.of("action","审核通过","note","审核","version",version));
    }

    @Test void oldAndResubmittedOrdersRetainTheSubmittedVersion(){
        long old=report("普通"),sentBack=report("普通");
        orders.advance("chief","CHIEF",sentBack,Map.of("action","退回补充","note","补充","version",1));
        Map<String,Object> change=Map.of("version",1,"amount",800,"note","降至 800 元");
        api.publish(admin,change);
        assertEquals("待派单",approve(old,1));
        orders.advance("patrol","PATROL",sentBack,Map.of("action","重新提交","note","已补充","version",2));
        assertEquals("待派单",approve(sentBack,3));
        long current=report("普通");
        assertEquals(2,db.one("select policy_version from work_order where id=?",current).get("policy_version"));
        assertEquals("待复审",approve(current,1));
        api.publish(admin,Map.of("version",2,"amount",2000,"note","上调复审起点"));
        assertEquals("待复审",approve(report("紧急"),1));
        assertEquals(409,assertThrows(ResponseStatusException.class,()->api.publish(admin,change)).getStatusCode().value());
    }

    @Test void assistantsCanOnlySeeTheOrderWhileAssignedAndCannotAcceptTheirOwnRepair(){
        long id=((Number)db.one("select id from work_order where no='WO-DEMO-002'").get("id")).longValue();
        assertEquals(403,assertThrows(ResponseStatusException.class,()->api.detail(tech2,id)).getStatusCode().value());
        orders.advance("tech","TECH",id,Map.of("action","发起协作","helper","tech2","note","核对水温","version",1));
        int task=((Number)db.one("select id from order_helper where order_id=?",id).get("id")).intValue();
        assertFalse(api.detail(tech2,id).containsKey("amount"));
        assertTrue(ops.workspace(tech2).get("orders").toString().contains("WO-DEMO-002"));
        assertEquals(409,assertThrows(ResponseStatusException.class,()->orders.advance("tech","TECH",id,
            Map.of("action","提交完工","note","过早完工","version",2))).getStatusCode().value());
        orders.advance("tech2","TECH",id,Map.of("action","提交协作","taskId",task,"note","水温正常","version",2));
        assertFalse(ops.workspace(tech2).get("orders").toString().contains("WO-DEMO-002"));
        assertEquals("待验收",orders.advance("tech","TECH",id,Map.of("action","提交完工","note","完成","version",3)));
        db.run("update staff set role_code='QA' where username='tech2'");
        assertEquals(403,assertThrows(ResponseStatusException.class,()->orders.advance("tech2","QA",id,
            Map.of("action","验收通过","note","本人协作","version",4))).getStatusCode().value());
    }
}
