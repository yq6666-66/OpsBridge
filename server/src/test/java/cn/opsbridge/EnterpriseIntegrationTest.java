package cn.opsbridge;

import java.util.*;
import java.sql.Timestamp;
import java.time.Instant;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
@Transactional
class EnterpriseIntegrationTest {
    @Autowired Db db;
    @Autowired KnowledgeApi knowledge;
    @Autowired ServiceJobs jobs;
    @Autowired ImportAccess access;
    final TestingAuthenticationToken auth=new TestingAuthenticationToken("chief","","ROLE_CHIEF");
    @Test void revokingScopeDuringDraftDropsAllSources(){
        var revoked=new KnowledgeApi(db,knowledge.metrics,knowledge.json){
            @Override Integer rank(String q,List<Entry> refs){
                assertFalse(refs.isEmpty());
                db.run("update staff set auth_version=auth_version+1 where username='chief'");
                return 0;
            }
        };
        var denied=assertThrows(ResponseStatusException.class,
            ()->revoked.ask(auth,Map.of("task","报修草稿","query","水温波动")));
        assertEquals(403,denied.getStatusCode().value());
    }
    @Test void referencesDoNotLoseDateAndPrivateNotesStayMasked(){
        String no="WO-20260101-ABCD1234";
        long id=db.insert("insert into work_order(no,device_code,description,category,status,reporter) values(?,'P-01','渗漏','其他','已验收','patrol')",no);
        db.run("insert into order_event(order_id,actor,action,note) values(?,'tech','提交完工','电话 13812345678，复测通过')",id);
        var offline=new KnowledgeApi(db,knowledge.metrics,knowledge.json);
        var response=offline.ask(auth,Map.of("task","维修总结","query",no));
        assertTrue(response.get("sources").toString().contains(no));
        assertFalse(response.toString().contains("13812345678"));
        assertTrue(response.get("answer").toString().contains("草稿功能已关闭"));
        assertTrue(offline.ask(new TestingAuthenticationToken("east","","ROLE_CHIEF"),Map.of("task","维修总结","query",no)).get("sources").toString().equals("[]"));
    }
    @Test void importExpiresAtDatabaseTime(){
        db.run("update staff set import_until=? where username='setup'",Timestamp.from(Instant.now().plusSeconds(30)));
        assertTrue(access.active("setup"));
        db.run("update staff set import_until=current_timestamp where username='setup'");
        assertFalse(access.active("setup"));
    }
    @Test void retryDeduplicatesAndSkipsStaleNotifications(){
        db.run("update bridge_outbox set state='已确认'");
        db.notify("chief","首条",null,"same");
        db.finish("same");
        db.notify("chief","次条",null,"same");
        assertTrue(jobs.deliver("WECOM"));
        assertEquals(1,db.rows("select * from bridge_outbox where state='失效'").size());
        db.run("update connector_mode set mode='回执丢失' where target='WECOM'");
        assertFalse(jobs.deliver("WECOM"));
        assertTrue(jobs.deliver("WECOM"));
        assertEquals(1,db.rows("select * from simulated_receipt where target='WECOM'").size());
    }
    @Test void repairDeadlineIsNotResetOnReturn(){
        long id=db.insert("insert into work_order(no,device_code,description,category,status,reporter,assignee,created_at,accepted_at) values('TEST-T13','P-01','模拟','其他','维修中','patrol','tech',?,current_timestamp)",Timestamp.from(Instant.now().minusSeconds(1750)));
        jobs.signal(id);
        jobs.signal(id);
        db.run("update work_order set status='待验收',created_at=? where id=?",Timestamp.from(Instant.now().minusSeconds(1920)),id);
        jobs.signal(id);
        assertEquals(1,db.rows("select 1 from sla_signal where order_id=?",id).size());
        db.run("update work_order set status='维修中' where id=?",id);
        jobs.signal(id);
        db.run("update work_order set created_at=? where id=?",Timestamp.from(Instant.now().minusSeconds(2160)),id);
        jobs.signal(id);
        jobs.signal(id);
        var rows=db.rows("select * from sla_signal where order_id=?",id);
        assertEquals(3,rows.size());
        assertEquals("lead",db.one("select recipient from sla_signal where stage='修复升级' and order_id=?",id).get("recipient"));
    }
}
