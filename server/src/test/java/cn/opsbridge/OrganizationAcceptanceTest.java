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
class OrganizationAcceptanceTest {
    @Autowired OrganizationApi org;
    @Autowired OperationsApi ops;
    @Autowired EnterpriseApi enterprise;
    @Autowired Db db;
    final TestingAuthenticationToken admin=new TestingAuthenticationToken("admin",null);

    private int createPost(String role,String area,String warehouse) {
        org.department(admin,Map.of("department","巡检组"));
        org.createPost(admin,Map.of("department","巡检组","name","晚班","role",role,
                "site","MAIN","area",area,"warehouse",warehouse));
        return (int) db.one("select id from org_post where department='巡检组'").get("id");
    }

    private int version(String user) {
        return (int)db.one("select auth_version from staff where username=?",user).get("auth_version");
    }

    @Test void scopedPostChangesRoleRevokesImportsAndArchivesOldLinks() {
        int id=createPost("PATROL","A区","NONE");
        db.run("update staff set import_until=current_timestamp where username='setup'");
        db.notify("setup","原岗位消息",null,"PREVIOUS");
        int before=version("setup");
        org.assign(admin,Map.of("username","setup","version",before,"postId",id));
        var user=db.one("select * from staff where username='setup'");
        assertEquals("巡检组",user.get("department"));
        assertEquals("PATROL",user.get("role_code"));
        assertEquals(before+1,version("setup"));
        assertNull(user.get("import_until"));
        assertTrue(db.allowed("setup","P-01"));
        assertFalse(db.allowed("setup","A-03"));
        assertFalse(db.warehouse("setup","WH01"));
        assertTrue(((List<?>)ops.inbox(new TestingAuthenticationToken("setup",null))).isEmpty());
        assertEquals("admin",db.one("select actor from config_revision where kind='岗位调整' and subject='setup'").get("actor"));
    }

    @Test void oldVersionAndUnfinishedWorkPreventReassignment() {
        int id=createPost("PATROL","A区","NONE");
        for (String username:List.of("tech","patrol","tech2")) {
            int version=version(username);
            int submitted=username.equals("tech2")?version+1:version;
            var error=assertThrows(ResponseStatusException.class,
                ()->org.assign(admin,Map.of("username",username,"version",submitted,"postId",id)));
            assertEquals(409,error.getStatusCode().value());
            assertEquals(version,version(username));
        }
    }

    @Test void handoverRequiresAnAuthorizedPeerAndPreservesTheOriginalOrder() {
        int id=((Number)db.one("select id from work_order where no='WO-DEMO-006'").get("id")).intValue();
        Map<String,Object> action=Map.of("username","tech","to","tech2","kind","ORDER","id",id);
        db.run("update staff set area_scope='B区' where username='tech2'");
        assertEquals(403,assertThrows(ResponseStatusException.class,()->org.handover(admin,action)).getStatusCode().value());
        db.run("update staff set area_scope='*' where username='tech2'");
        org.handover(admin,action);
        var order=db.one("select * from work_order where id=?",id);
        assertEquals(2,order.get("version"));
        assertEquals("tech2",order.get("assignee"));
        assertEquals("待接单",order.get("status"));
        assertEquals("tech2",db.one("select username from inbox where order_id=? and done=false",id).get("username"));
        assertEquals(409,assertThrows(ResponseStatusException.class,()->org.handover(admin,action)).getStatusCode().value());
    }

    @Test void patrolHandoverReassignsOnlyTheChosenTask() {
        int post=createPost("PATROL","A区","NONE");
        org.assign(admin,Map.of("username","tech2","version",version("tech2"),"postId",post));
        int id=((Number)db.one("select id from inspection_task where device_code='P-01' and status='待巡检'").get("id")).intValue();
        org.handover(admin,Map.of("username","patrol","to","tech2","kind","TASK","id",id));
        assertEquals("tech2",db.one("select assignee from inspection_task where id=?",id).get("assignee"));
        assertEquals("patrol",db.one("select assignee from inspection_task where device_code='F-04' and status='待巡检'").get("assignee"));
        assertEquals(1,db.rows("select * from inbox where username='tech2' and device_code='P-01' and done=false").size());
    }

    @Test void onlyAdminMayManageBusinessPostsAndNoAdminPostCanBeCreated() {
        var chief=new TestingAuthenticationToken("chief",null);
        assertEquals(403,assertThrows(ResponseStatusException.class,()->org.directory(chief)).getStatusCode().value());
        assertEquals(403,assertThrows(ResponseStatusException.class,()->createPost("ADMIN","*","*")).getStatusCode().value());
        assertEquals(403,assertThrows(ResponseStatusException.class,()->enterprise.grant(admin,
            Map.of("username","admin","site","MAIN","warehouse","*","area","*"))).getStatusCode().value());
        assertEquals(409,assertThrows(ResponseStatusException.class,()->OrganizationApi.validateScope("MAIN","*","WH03",false)).getStatusCode().value());
        OrganizationApi.validateScope("EAST","*","WH03",false);
    }
}
