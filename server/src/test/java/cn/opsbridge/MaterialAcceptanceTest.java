package cn.opsbridge;

import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties={
    "spring.datasource.url=jdbc:h2:mem:material_acceptance;MODE=MySQL;DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=15000",
    "spring.datasource.hikari.maximum-pool-size=4","ops.jobs=false"
})
@ActiveProfiles("test")
@DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_CLASS)
@Execution(ExecutionMode.SAME_THREAD)
class MaterialAcceptanceTest {
    @Autowired Db db;
    @Autowired Inventory inventory;
    @Autowired StockService stock;
    @Autowired StockApi api;
    @Autowired OperationsApi ops;
    @Autowired KnowledgeApi knowledge;
    @Autowired WorkOrders orders;
    @Autowired ServiceJobs jobs;
    @Autowired PlatformTransactionManager manager;

    private int num(String sql,Object... args){return db.jdbc.queryForObject(sql,Integer.class,args);}
    private TestingAuthenticationToken user(String name){return new TestingAuthenticationToken(name,"");}
    private void eq(int expected,Object value){
        assertEquals(0,new BigDecimal(value.toString()).compareTo(BigDecimal.valueOf(expected)),value.toString());
    }
    private Map<?,?> view(String name){return (Map<?,?>)api.materials(user(name),7);}
    private Map<?,?> item(String account,String table,String part){
        return (Map<?,?>)((List<?>)view(account).get(table)).stream()
                .filter(x->part.equals(((Map<?,?>)x).get("partCode"))).findFirst().orElseThrow();
    }
    private int create(String part,int units,int price){
        db.run("insert into part values(?,'机械密封圈','密封件','DN50','件')",part);
        db.run("insert into stock values(?,'A01',?,2)",part,units);
        db.run("insert into stock_ledger(voucher,part_code,bin,delta,price,kind,actor) values(?,?,'A01',?,?,'OPENING','admin')",
                "QC-"+part,part,units,price);
        return Math.toIntExact(db.insert("""
                insert into work_order(no,device_code,description,category,status,reporter,assignee)
                values(?,'P-01','轴封渗水','机械故障','维修中','patrol','tech')
                ""","WO-"+part));
    }
    private int approve(int id,String part,int qty){
        int p=Integer.parseInt(inventory.apply("tech","TECH",Map.of("partCode",part,"bin","A01","qty",qty,"orderId",id)));
        inventory.handle("chief","CHIEF",p,Map.of("action","批准"));
        return p;
    }
    private int issue(int pick){
        String voucher=inventory.handle("store","STORE",pick,Map.of("action","出库"));
        return num("select id from stock_movement where voucher=?",voucher);
    }
    private void balance(String part,String wh,int n,int cost){
        assertEquals(1,num("select count(*) from stock_book where warehouse=? and part_code=? and qty=? and amount=?",wh,part,n,cost));
    }

    @Test @Transactional void t14_01_02_03_04_purchaseReturnAndForecast(){
        String p="M1401";
        int id=create(p,4,10);
        stock.supplier("store",Map.of("partCode",p,"name","模拟供应甲","quote",16,"leadDays",14,"enabled",true));
        int vendor=num("select id from stock_supplier where part_code=? and quote=16 and lead_days=14",p);
        String voucher=inventory.receipt("store","STORE",Map.of("supplierId",vendor,"partCode",p,"bin","A01","qty",6,"price",15));
        var purchase=item("store","movements",p);
        assertEquals(voucher,purchase.get("voucher"));
        assertEquals("模拟供应甲",purchase.get("supplier"));
        eq(15,purchase.get("unitPrice"));
        eq(90,purchase.get("amount"));
        assertNotNull(purchase.get("createdAt"));
        assertEquals(1,num("select count(*) from stock_movement where voucher=? and cast(created_at as date)=current_date",voucher));
        var before=item("chief","balances",p);
        eq(10,before.get("qty"));eq(130,before.get("amount"));eq(13,before.get("average"));
        int line=issue(approve(id,p,5));
        long ret=Long.parseLong(stock.requestReturn("tech",Map.of("issueLineId",line,"qty",2)).substring(3));
        int rows=num("select count(*) from stock_movement where part_code=?",p);
        var exceeded=assertThrows(ResponseStatusException.class,()->stock.requestReturn("tech",Map.of("issueLineId",line,"qty",4)));
        assertEquals(409,exceeded.getStatusCode().value());
        assertTrue(exceeded.getReason().contains("可再申请 3 件"));
        eq(3,item("tech","issues",p).get("available"));
        assertEquals(1,num("select count(*) from stock_return where issue_line_id=?",line));
        assertEquals(rows,num("select count(*) from stock_movement where part_code=?",p));
        balance(p,"WH01",5,65);
        String receipt=stock.receive("store",ret);
        assertEquals(receipt,stock.receive("store",ret));
        assertEquals(1,num("select count(*) from stock_movement where part_code=? and kind='退料' and delta=2 and amount=26",p));
        var finalBook=item("store","balances",p);
        eq(7,finalBook.get("qty"));eq(91,finalBook.get("amount"));eq(3,finalBook.get("usedQty"));
        eq(2,finalBook.get("safety"));eq(14,finalBook.get("leadDays"));eq(1,finalBook.get("suggested"));
        eq(39,stock.cost(id).get("material"));
    }

    private String move(String part,boolean inbound,int qty){
        return stock.transfer("store",Map.of("partCode",part,"fromWarehouse",inbound?"WH01":"WH02",
                "toWarehouse",inbound?"WH02":"WH01","fromBin",inbound?"A01":"B01","toBin",inbound?"B01":"A01","qty",qty));
    }

    private <T> T contend(Supplier<?> first,Supplier<T> second) throws Exception {
        var tx=new TransactionTemplate(manager);
        try(var executor=Executors.newSingleThreadExecutor()){
            Future<T> pending=tx.execute(status->{
                first.get();
                Future<T> other=executor.submit(()->tx.execute(otherStatus->second.get()));
                long limit=System.nanoTime()+TimeUnit.SECONDS.toNanos(7);
                while(num("select count(*) from information_schema.sessions where blocker_id=session_id()")==0){
                    if(other.isDone()||System.nanoTime()>limit)fail("第二事务未观察到锁等待");
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
                }
                return other;
            });
            return pending.get(10,TimeUnit.SECONDS);
        }
    }

    private String finish(int id){
        return orders.advance("tech","TECH",id,Map.of("action","提交完工","version",1,"note","完成复测"));
    }

    @Test void t14_05_receiveAndFinishInBothOrders() throws Exception {
        var tx=new TransactionTemplate(manager);
        for(boolean receivingFirst:List.of(true,false)){
            String p=receivingFirst?"M1405A":"M1405B";
            int id=create(p,5,13);
            int line=tx.execute(t->issue(approve(id,p,3)));
            long ret=Long.parseLong(stock.requestReturn("tech",Map.of("issueLineId",line,"qty",1)).substring(3));
            assertTrue(stock.pending(id));
            if(receivingFirst){
                assertEquals("待验收",contend(()->stock.receive("store",ret),()->finish(id)));
            }else{
                String voucher=contend(()->{
                    var denied=assertThrows(ResponseStatusException.class,()->finish(id));
                    assertEquals(409,denied.getStatusCode().value());
                    assertTrue(denied.getReason().contains("退料"));
                    return denied;
                },()->stock.receive("store",ret));
                assertEquals(1,num("select count(*) from work_order where id=? and status='维修中'",id));
                assertEquals(voucher,stock.receive("store",ret));
                assertEquals("待验收",tx.execute(t->finish(id)));
            }
            assertFalse(stock.pending(id));
            assertEquals(1,num("select count(*) from stock_movement where order_id=? and kind='退料' and amount=13",id));
            assertEquals(1,num("select count(*) from order_event where order_id=? and action='提交完工'",id));
            balance(p,"WH01",3,39);
        }
    }

    @Test void t15_03_opposingTransfersBalancePerVoucher() throws Exception {
        String p="M1503";
        create(p,5,13);
        move(p,true,2);
        balance(p,"WH01",3,39);balance(p,"WH02",2,26);
        var all=new ArrayList<String>();
        all.add(contend(()->all.add(move(p,true,1)),()->move(p,false,1)));
        assertEquals(2,new HashSet<>(all).size());
        for(int i=0;i<2;i++){
            String out=i==0?"WH01":"WH02",in=i==0?"WH02":"WH01";
            assertEquals(1,num("select count(*) from stock_movement where voucher=? and warehouse=? and delta=-1 and amount=-13",all.get(i),out));
            assertEquals(1,num("select count(*) from stock_movement where voucher=? and warehouse=? and delta=1 and amount=13",all.get(i),in));
        }
        balance(p,"WH01",3,39);balance(p,"WH02",2,26);
    }

    @Test @Transactional void t15_04_frozenAndOtherApprovedIssues(){
        int a=create("M1504A",5,13),b=create("M1504B",5,13);
        int locked=approve(a,"M1504A",1),open=approve(b,"M1504B",1);
        stock.startTake("store",Map.of("warehouse","WH01","partCode","M1504A","bin","A01"));
        var denied=assertThrows(ResponseStatusException.class,()->issue(locked));
        assertEquals(409,denied.getStatusCode().value());
        assertTrue(denied.getReason().contains("冻结"));
        assertEquals(1,num("select count(*) from picking where id=? and status='待出库' and issue_no is null",locked));
        assertEquals(0,num("select count(*) from stock_movement where order_id=?",a));
        issue(open);
        assertEquals(1,num("select count(*) from stock_movement where order_id=? and kind='出库' and delta=-1",b));
        balance("M1504A","WH01",5,65);balance("M1504B","WH01",4,52);
    }

    @Test @Transactional void t15_05_selfReviewDoesNotUnfreezeSecondary(){
        String p="M1505";
        create(p,5,13);
        move(p,true,2);
        long id=Long.parseLong(stock.startTake("store",Map.of("warehouse","WH02","partCode",p,"bin","B01")));
        stock.take("store","STORE","count",id,Map.of("actual",1));
        db.run("update staff set role_code='CHIEF' where username='store'");
        var denied=assertThrows(ResponseStatusException.class,()->stock.take("store","CHIEF","review",id,Map.of("note","自复核")));
        assertEquals(403,denied.getStatusCode().value());
        assertEquals(1,num("select count(*) from stock_take where id=? and status='待复核' and actual=1 and reviewer is null and voucher is null",id));
        db.run("update staff set role_code='STORE' where username='store'");
        var frozen=assertThrows(ResponseStatusException.class,()->move(p,false,1));
        assertTrue(frozen.getReason().contains("冻结"));
        balance(p,"WH02",2,26);
        assertEquals(0,num("select count(*) from stock_movement where part_code=? and kind='盘点'",p));
    }

    @Test @Transactional void t17_01_05_foreignMessageAndKnowledgeStayHidden(){
        var viewer=user("chief");
        int count=((List<?>)ops.inbox(viewer)).size();
        String no="WO-20260701-DEAD1234",marker="银叶齿套错位";
        long id=db.insert("""
            insert into work_order(no,device_code,description,category,status,reporter,assignee)
            values(?,'EAST-01',?,'其他','已验收','east','tech2')
            """,no,marker);
        orders.log(id,"tech2","提交完工","专属青槐处理步骤");
        db.notify("chief","限制消息 "+no,id,"FOREIGN");
        assertEquals(count,((List<?>)ops.inbox(viewer)).size());
        var workspace=ops.workspace(viewer);
        assertFalse(workspace.toString().contains(no));
        assertFalse(workspace.toString().contains(marker));
        assertEquals(403,assertThrows(ResponseStatusException.class,()->api.cost(viewer,id)).getStatusCode().value());
        var prompt=Map.<String,Object>of("task","相似案例","query",marker);
        assertTrue(knowledge.ask(user("east"),prompt).toString().contains(no));
        var hidden=knowledge.ask(viewer,prompt);
        assertEquals(List.of(),hidden.get("sources"));
        assertEquals(knowledge.ask(viewer,Map.of("task","相似案例","query","星羽喷嘴错位")),hidden);
        for(String secret:List.of(no,marker,"青槐","EAST-01"))assertFalse(hidden.toString().contains(secret));
    }

    @Test @Transactional void t17_04_sameLookupDropsPriceAndDetails(){
        String p="M1704";
        int id=create(p,5,13);
        issue(approve(id,p,1));
        eq(13,((Map<?,?>)api.cost(user("chief"),id)).get("material"));
        eq(13,item("chief","balances",p).get("average"));
        var limited=item("chief2","balances",p);
        eq(4,limited.get("qty"));
        assertFalse(limited.containsKey("amount")||limited.containsKey("average"));
        assertFalse(item("chief2","movements",p).containsKey("unitPrice"));
        assertFalse(item("chief2","issues",p).containsKey("issueAmount"));
        assertEquals(403,assertThrows(ResponseStatusException.class,()->api.cost(user("chief2"),id)).getStatusCode().value());
        assertEquals(403,assertThrows(ResponseStatusException.class,()->api.materials(user("summary"),7)).getStatusCode().value());
        var restricted=ops.workspace(user("summary"));
        for(String field:List.of("orders","stock","ledger","events"))assertEquals(List.of(),restricted.get(field));
    }

    @Test @Transactional void t21_03_05_issueAckReplayAndStaleApproval(){
        db.run("update bridge_outbox set state='已确认'");
        String p="M2103";
        int id=create(p,5,13);
        int pick=approve(id,p,1);
        int msg=num("select id from inbox where ref=? and done=true","PK"+pick);
        String messageKey="MSG-"+msg;
        int line=issue(pick);
        String key="STOCK-"+line;
        db.run("update connector_mode set mode='回执丢失' where target='ERP'");
        assertFalse(jobs.deliver("ERP"));
        String ack=db.one("select receipt from simulated_receipt where target='ERP' and event_key=?",key).get("receipt").toString();
        assertEquals(1,num("select count(*) from bridge_outbox where event_key=? and state='待发送' and tries=1",key));
        assertTrue(jobs.deliver("ERP"));
        assertFalse(jobs.deliver("ERP"));
        assertEquals(1,num("select count(*) from bridge_outbox where event_key=? and state='已确认' and tries=2 and receipt=?",key,ack));
        assertEquals(1,num("select count(*) from simulated_receipt where target='ERP' and event_key=?",key));
        assertEquals(1,num("select count(*) from stock_movement where order_id=? and delta=-1 and amount=-13",id));
        assertEquals(1,num("select count(*) from stock_ledger where part_code=? and kind='出库' and delta=-1",p));
        balance(p,"WH01",4,52);
        assertTrue(jobs.deliver("WECOM"));
        assertEquals(1,num("select count(*) from bridge_outbox where event_key=? and state='失效'",messageKey));
        assertEquals(0,num("select count(*) from simulated_receipt where event_key=?",messageKey));
        assertEquals(1,num("select count(*) from picking where id=? and status='已出库'",pick));
        assertEquals(1,num("select count(*) from work_order where id=? and status='维修中'",id));
        assertEquals(0,num("select count(*) from inbox where ref=? and done=false","PK"+pick));
        assertEquals(1,num("select count(*) from inbox where id=? and done=true",msg));
    }
}
