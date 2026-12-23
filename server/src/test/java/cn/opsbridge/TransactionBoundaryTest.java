package cn.opsbridge;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:ops_tx_boundary;MODE=MySQL;DATABASE_TO_LOWER=TRUE"})
@ActiveProfiles("test")
class TransactionBoundaryTest {
    @Autowired Db db;
    @Autowired Inventory inventory;
    @Autowired WorkOrders orders;
    @Autowired PlatformTransactionManager manager;

    @Autowired OperationsApi api;

    @Test @org.springframework.transaction.annotation.Transactional
    void changingAreaBlocksOldInboxLinksAndReceipts() throws Exception {
        var actor=new org.springframework.security.authentication.TestingAuthenticationToken("patrol",null);
        long old=db.insert("insert into inbox(username,title,ref,device_code) values('patrol','旧通知','TEST1','L-05')");
        long unread=db.insert("insert into inbox(username,title,ref,device_code) values('patrol','未读通知','TEST2','L-05')");
        var request=new org.springframework.mock.web.MockHttpServletRequest();
        request.setAttribute("requestId","inbox-test");
        request.setRequestURI("/api/v1/inbox/"+old+"/read");
        assertEquals(""+old,api.write(actor,request,Map.of(),"first",""+old).get("result"));
        db.run("update staff set area_scope='A区' where username='patrol'");
        assertEquals(403,assertThrows(ResponseStatusException.class,
            ()->api.write(actor,request,Map.of(),"first",""+old)).getStatusCode().value());
        request.setRequestURI("/api/v1/inbox/"+unread+"/read");
        assertEquals(403,assertThrows(ResponseStatusException.class,
            ()->api.write(actor,request,Map.of(),"second",""+unread)).getStatusCode().value());
        assertEquals(false,db.one("select seen from inbox where id=?",unread).get("seen"));
        assertTrue(db.rows("select actor from operation_log where actor='patrol' and op_key='second'").isEmpty());
    }

    @Test void selfAcceptanceIsRejectedEvenAfterRoleChange(){
        new TransactionTemplate(manager).executeWithoutResult(tx->{
            long id=db.insert("insert into work_order(no,device_code,description,category,status,reporter,assignee) values('T01-SAME','P-01','测试','其他','待验收','patrol','tech')");
            db.run("update staff set role_code='QA' where username='tech'");
            Map<String,Object> action=Map.of("action","验收通过","version",1,"note","同一人换岗");
            var error=assertThrows(ResponseStatusException.class,()->orders.advance("tech","QA",id,action));
            assertEquals(403,error.getStatusCode().value());
            assertEquals("待验收",db.one("select status from work_order where id=?",id).get("status"));
            assertEquals("已验收",orders.advance("qa","QA",id,action));
            tx.setRollbackOnly();
        });
    }
    Map<String,Integer> sizes(){
        Map<String,Integer> values=new TreeMap<>();
        for(String table:List.of("stock_movement","stock_ledger","bridge_outbox","simulated_receipt","work_order","order_event","inbox","picking"))
            values.put(table,db.jdbc.queryForObject("select count(*) from "+table,Integer.class));
        return values;
    }
    @Test void bothExternalTargetsRemainEmptyOnRollback(){
        var before=sizes();
        var tx=new TransactionTemplate(manager);
        var exception=assertThrows(IllegalStateException.class,()->tx.executeWithoutResult(status->{
            long id=db.insert("insert into work_order(no,device_code,description,category,status,reporter,assignee) values('T21-ROLLBACK','P-01','测试','其他','维修中','patrol','tech')");
            long pick=Long.parseLong(inventory.apply("tech","TECH",Map.of("orderId",(int)id,"qty",1,"partCode","SP-001","bin","A01")));
            inventory.handle("chief","CHIEF",pick,Map.of("action","批准"));
            inventory.handle("store","STORE",pick,Map.of("action","出库"));
            assertEquals(2,db.one("select qty from stock where part_code='SP-001' and bin='A01'").get("qty"));
            assertEquals(2,db.rows("select distinct target from bridge_outbox where state='待发送'").size());
            throw new IllegalStateException("演练事务提交前故障");
        }));
        assertEquals("演练事务提交前故障",exception.getMessage());
        assertEquals(before,sizes());
        assertEquals(3,db.one("select qty from stock where part_code='SP-001' and bin='A01'").get("qty"));
    }
    @Test void bothTaskEntryPointsRejectWrongArea(){
        new TransactionTemplate(manager).executeWithoutResult(tx->{
            long id=db.insert("insert into inspection_task(device_code,period,assignee) values('L-05','2031-05-30','patrol')");
            db.run("update staff set area_scope='A区' where username='patrol'");
            var rejected=assertThrows(ResponseStatusException.class,()->orders.inspect("patrol","PATROL",id,
                Map.of("deviceCode","L-05","remark","手输或扫码均使用同一命令","abnormal",false)));
            assertEquals(403,rejected.getStatusCode().value());
            assertEquals("待巡检",db.one("select status from inspection_task where id=?",id).get("status"));
            tx.setRollbackOnly();
        });
    }
}
