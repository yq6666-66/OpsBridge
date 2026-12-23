package cn.opsbridge;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;

/** Separate in-memory database. Some tests intentionally commit across multiple connections. */
@SpringBootTest(properties={
    "spring.datasource.url=jdbc:h2:mem:ops_stock_boundary;MODE=MySQL;DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=15000",
    "spring.datasource.hikari.maximum-pool-size=4","ops.jobs=false"
})
@ActiveProfiles("test")
@DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_CLASS)
@Execution(ExecutionMode.SAME_THREAD)
class StockBoundaryTest {
    @Autowired Db db;
    @Autowired StockApi api;
    @Autowired StockService service;
    @Autowired StockAccounting accounts;
    @Autowired WorkOrders orders;
    @Autowired Inventory inventory;
    @Autowired PlatformTransactionManager manager;

    @BeforeEach void onlyThisH2Database() throws Exception {
        try(var connection=db.jdbc.getDataSource().getConnection()){
            assertTrue(connection.getMetaData().getURL().startsWith("jdbc:h2:mem:ops_stock_boundary"));
        }
    }

    private int count(String query,Object... args){
        return db.jdbc.queryForObject(query,Integer.class,args);
    }

    private int order(String test){
        long id=db.insert("""
            insert into work_order(no,device_code,description,category,status,reporter,assignee)
            values(?,'P-01','轴封渗水','机械故障','维修中','patrol','tech')
            """,test);
        return Math.toIntExact(id);
    }

    private String command(String actor,String endpoint,Map<String,Object> body) throws Exception {
        var request=new MockHttpServletRequest("POST","/api/v1/"+endpoint);
        String key=UUID.randomUUID().toString();
        request.setAttribute("requestId",key);
        return api.command(new TestingAuthenticationToken(actor,""),request,null,key,body).get("result");
    }

    @Test @Transactional
    void t01_06_sameEmployeeCannotApproveLaborAfterRoleChange() throws Exception {
        int id=order("T01-06");
        var ref=command("tech","labor-entries",Map.of("orderId",id,"hours",0.5));
        db.run("update staff set role_code='CHIEF',price_access=true where username='tech'");
        assertTrue(db.canPrice("tech"));
        assertTrue(db.allowed("tech","P-01"));
        assertTrue(db.warehouse("tech","WH01"));
        var request=new MockHttpServletRequest("POST","/api/v1/labor-entries/"+ref+"/review");
        request.setAttribute("requestId",UUID.randomUUID().toString());
        var error=assertThrows(ResponseStatusException.class,()->api.command(
                new TestingAuthenticationToken("tech",""),request,Long.valueOf(ref),
                UUID.randomUUID().toString(),Map.of("rate",60)));
        assertEquals(403,error.getStatusCode().value());
        assertEquals(1,count("""
            select count(*) from labor_entry where order_id=? and actor='tech' and hours=0.5
            and rate is null and reviewer is null and reviewed_at is null
            """,id));
        assertEquals(0,BigDecimal.ZERO.compareTo((BigDecimal)service.cost(id).get("labor")));
        assertEquals(0,count("select count(*) from order_event where order_id=? and action='工时核定'",id));
    }

    private void purchase(String part){
        db.run("insert into part values(?,'机械密封圈','密封件','DN50','件')",part);
        new TransactionTemplate(manager).executeWithoutResult(t->inventory.receipt("store","STORE",
                Map.of("partCode",part,"bin","A01","qty",5,"price",13)));
    }

    private Map<String,Object> transfer(String part){
        return Map.of("partCode",part,"fromWarehouse","WH01","fromBin","A01",
                "toWarehouse","WH02","toBin","B01","qty",2);
    }

    private void unchanged(String part,int queued){
        assertEquals(1,count("select count(*) from stock where part_code=? and qty=5",part));
        assertEquals(0,count("select count(*) from stock_aux_bin where part_code=?",part));
        assertEquals(1,count("select count(*) from stock_book where part_code=?",part));
        assertEquals(1,count("select count(*) from stock_book where part_code=? and warehouse='WH01' and qty=5 and amount=65",part));
        assertEquals(1,count("select count(*) from stock_ledger where part_code=?",part));
        assertEquals(1,count("select count(*) from stock_movement where part_code=?",part));
        assertEquals(queued,count("select count(*) from bridge_outbox"));
    }

    @Test void t15_02_failureOnDestinationJournalRollsBackBothSides() throws Exception {
        purchase("T15-02");
        int queued=count("select count(*) from bridge_outbox");
        // H2 DDL is outside the business transaction. Only the destination's final journal insert fails.
        db.run("""
            alter table stock_movement add constraint t15_reject_destination
            check (not (part_code='T15-02' and warehouse='WH02' and kind='调入'))
            """);
        try {
            var failure=assertThrows(DataIntegrityViolationException.class,
                    ()->command("store","transfers",transfer("T15-02")));
            assertTrue(failure.getMostSpecificCause().getMessage().toLowerCase(java.util.Locale.ROOT)
                    .contains("t15_reject_destination"));
            unchanged("T15-02",queued);
        } finally {
            db.run("alter table stock_movement drop constraint t15_reject_destination");
        }
        String voucher=command("store","transfers",transfer("T15-02"));
        assertEquals(2,count("select count(*) from stock_movement where voucher=?",voucher));
        assertEquals(1,count("select count(*) from stock_book where part_code='T15-02' and warehouse='WH02' and qty=2 and amount=26"));
    }

    @Test @Transactional
    void t17_03_sourceWarehouseAccessAloneIsInsufficient(){
        purchase("T17-03");
        int queued=count("select count(*) from bridge_outbox");
        db.run("update staff set warehouse_scope='WH01' where username='store'");
        assertTrue(db.warehouse("store","WH01"));
        assertFalse(db.warehouse("store","WH02"));
        var denied=assertThrows(ResponseStatusException.class,()->command("store","transfers",transfer("T17-03")));
        assertEquals(403,denied.getStatusCode().value());
        unchanged("T17-03",queued);
    }

    @Test void t23_03_mismatchedLegacyRowsAbortAndDoNotLeavePartialBackfill(){
        db.run("insert into part values('T23-03','机械密封圈','密封件','DN50','件')");
        db.run("insert into stock values('T23-03','A01',4,2)");
        db.run("""
            insert into stock_ledger(voucher,part_code,bin,delta,price,kind,actor)
            values('QC-T23-03','T23-03','A01',3,10,'OPENING','admin')
            """);
        try {
            var denied=assertThrows(ResponseStatusException.class,()->accounts.run(null));
            assertEquals(409,denied.getStatusCode().value());
            assertTrue(denied.getReason().contains("T23-03") && denied.getReason().contains("不一致"));
            assertEquals(1,count("select count(*) from stock where part_code='T23-03' and qty=4"));
            assertEquals(1,count("select count(*) from stock_ledger where part_code='T23-03' and delta=3 and price=10"));
            assertEquals(0,count("select count(*) from stock_book where part_code='T23-03'"));
            assertEquals(0,count("select count(*) from stock_movement where part_code='T23-03'"));
        } finally {
            db.run("update stock set qty=3 where part_code='T23-03'");
        }
        accounts.run(null);
        accounts.run(null);
        assertEquals(1,count("select count(*) from stock_book where part_code='T23-03' and qty=3 and amount=30"));
        assertEquals(1,count("select count(*) from stock_movement where part_code='T23-03' and voucher='QC-T23-03'"));
    }

    @Test void t14_07_returnLocksOrderBeforeCompletion() throws Exception { race(true); }
    @Test void t14_07_completionLocksOrderBeforeReturn() throws Exception { race(false); }

    private void race(boolean returnFirst) throws Exception {
        String part=returnFirst?"T14-07-A":"T14-07-B";
        int id=order(part);
        purchase(part);
        var tx=new TransactionTemplate(manager);
        tx.executeWithoutResult(t->{
            int pick=Integer.parseInt(inventory.apply("tech","TECH",
                    Map.of("orderId",id,"partCode",part,"bin","A01","qty",1)));
            inventory.handle("chief","CHIEF",pick,Map.of("action","批准"));
            inventory.handle("store","STORE",pick,Map.of("action","出库"));
        });
        int line=count("select id from stock_movement where order_id=? and kind='出库'",id);
        Runnable request=()->service.requestReturn("tech",Map.of("issueLineId",line,"qty",1));
        Runnable complete=()->orders.advance("tech","TECH",id,
                Map.of("action","提交完工","version",1,"note","完成复测"));
        Runnable winner=returnFirst?request:complete;
        Runnable contender=returnFirst?complete:request;

        // Wait for an observed database lock conflict before committing the first transaction.
        // An accidental sequential run must not be reported as a concurrent check.
        try(var executor=Executors.newSingleThreadExecutor()){
            Future<ResponseStatusException> outcome=tx.execute(first->{
                winner.run();
                Future<ResponseStatusException> other=executor.submit(()->assertThrows(
                        ResponseStatusException.class,()->tx.executeWithoutResult(second->contender.run())));
                long end=System.nanoTime()+Duration.ofSeconds(7).toNanos();
                while(count("select count(*) from information_schema.sessions where blocker_id=session_id()")==0){
                    if(other.isDone()||System.nanoTime()>end)fail("第二个连接未等到工单锁");
                    java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
                }
                return other;
            });
            var conflict=outcome.get(10,TimeUnit.SECONDS);
            assertEquals(409,conflict.getStatusCode().value());
            assertTrue(conflict.getReason().contains(returnFirst?"结清退料":"提交完工"));
        }
        assertEquals(returnFirst?"维修中":"待验收",db.one("select status from work_order where id=?",id).get("status"));
        assertEquals(returnFirst?1:0,count("select count(*) from stock_return where issue_line_id=?",line));
        assertEquals(returnFirst,service.pending(id));
        assertEquals(returnFirst?0:1,count("select count(*) from order_event where order_id=? and action='提交完工'",id));
        assertEquals(1,count("select count(*) from stock where part_code=? and qty=4",part));
        assertEquals(0,count("select count(*) from stock_movement where order_id=? and kind='退料'",id));
    }
}
