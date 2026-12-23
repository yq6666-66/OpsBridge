package cn.opsbridge;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties="spring.datasource.url=jdbc:h2:mem:ops_approvals;MODE=MySQL;DATABASE_TO_LOWER=TRUE")
@ActiveProfiles("test")
@Transactional
class ApprovalAcceptanceTest {
    @Autowired WorkOrders orders;
    @Autowired Db db;

    private long report(int amount, String priority) {
        var no=orders.report("patrol","PATROL",Map.of("category","其他","deviceCode","P-01",
            "description","复审核对","estimate",amount,"priority",priority),null);
        var row=db.one("select id,policy_limit from work_order where no=?",no);
        assertEquals(1000,((Number)row.get("policy_limit")).intValue());
        return ((Number)row.get("id")).longValue();
    }
    private String approve(long id, String actor, String role, int version) {
        return orders.advance(actor,role,id,Map.of("action",version==1?"审核通过":"复审通过",
            "version",version,"note","已核查","round",1));
    }
    private int reviews(long id) {
        return db.rows("select id from inbox where order_id=? and title like '待复审%' and done=false",id).size();
    }
    @Test void t18_01_belowThreshold() {
        long id=report(999,"普通");
        assertEquals("待派单",approve(id,"chief","CHIEF",1));
        assertEquals(0,reviews(id));
        assertEquals(1,db.rows("select id from inbox where order_id=? and done=false",id).size());
    }
    @Test void t18_03_reviewerIdentitySurvivesRoleChange() {
        long id=report(100,"紧急");
        assertEquals("待复审",approve(id,"chief","CHIEF",1));
        db.run("update staff set role_code='LEAD' where username='chief'");
        assertEquals(403,assertThrows(ResponseStatusException.class,()->approve(id,"chief","LEAD",2)).getStatusCode().value());
        assertEquals(1,reviews(id));
        assertEquals("待复审",db.one("select status from work_order where id=?",id).get("status"));
    }
    @Test void t18_04_twoReasonsOneReview() {
        long id=report(1000,"紧急");
        assertEquals("待复审",approve(id,"chief","CHIEF",1));
        assertEquals(1,reviews(id));
        assertEquals("待派单",approve(id,"lead","LEAD",2));
        assertEquals(0,reviews(id));
        assertEquals(1,((Number)db.one("select review_round from work_order where id=?",id).get("review_round")).intValue());
        for(String action:new String[]{"审核通过","复审通过"})
            assertEquals(1,db.rows("select actor from order_event where order_id=? and action=?",id,action).size());
    }
    @Test void t18_06_reporterCannotReviewAfterRoleChange() {
        long id=report(1000,"普通");
        db.run("update staff set role_code='CHIEF' where username='patrol'");
        assertEquals(403,assertThrows(ResponseStatusException.class,()->approve(id,"patrol","CHIEF",1)).getStatusCode().value());
        assertEquals("待审核",db.one("select status from work_order where id=?",id).get("status"));
        assertEquals(1,db.rows("select actor from order_event where order_id=?",id).size());
    }
}
