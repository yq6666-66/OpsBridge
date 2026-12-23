package cn.opsbridge;

import java.math.BigDecimal;
import java.util.Map;
import org.junit.jupiter.api.*;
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
class StockIntegrationTest {
    @Autowired Db db;
    @Autowired Inventory inventory;
    @Autowired WorkOrders orders;
    @Autowired StockService stock;
    @Autowired StockApi api;
    @Autowired StockAccounting accounts;
    int order;
    static final String PART="T14-BEARING";

    @BeforeEach void init(){
        order=db.jdbc.queryForObject("select id from work_order where no='WO-DEMO-002'",Integer.class);
        db.run("insert into part values(?,'轴承','轴承','M','件')",PART);
        db.run("insert into stock values(?,'A01',4,2)",PART);
        db.run("insert into stock_ledger(voucher,part_code,bin,delta,price,kind,actor) values('QC-T14',?,'A01',4,10,'OPENING','admin')",PART);
    }

    int issue(){
        var quote=Map.<String,Object>of("partCode",PART,"quote",16,"leadDays",2,"name","模拟供应","enabled",true);
        stock.supplier("store",quote);
        int supplier=db.jdbc.queryForObject("select id from stock_supplier where part_code=?",Integer.class,PART);
        inventory.receipt("store","STORE",Map.of("partCode",PART,"bin","A02","qty",6,"price",15,"supplierId",supplier));
        int id=Integer.parseInt(inventory.apply("tech","TECH",Map.of("partCode",PART,"bin","A02","qty",5,"orderId",order)));
        inventory.handle("chief","CHIEF",id,Map.of("action","批准"));
        inventory.handle("store","STORE",id,Map.of("action","出库"));
        return db.jdbc.queryForObject("select id from stock_movement where order_id=? and part_code=?",Integer.class,order,PART);
    }
    void checkBalance(String warehouse,int qty,String amount){
        var r=db.one("select * from stock_book where part_code=? and warehouse=?",PART,warehouse);
        assertEquals(qty,((Number)r.get("qty")).intValue());
        assertEquals(new BigDecimal(amount),r.get("amount"));
    }
    @Test void weightedAverageAndLabor(){
        int line=issue();
        String no=stock.requestReturn("tech",Map.of("issueLineId",line,"qty",2));
        long id=Long.parseLong(no.substring(3));
        assertTrue(stock.pending(order));
        assertThrows(ResponseStatusException.class,()->stock.requestReturn("tech",Map.of("issueLineId",line,"qty",4)));
        var blocked=assertThrows(ResponseStatusException.class,()->orders.advance("tech","TECH",order,Map.of("action","提交完工","version",1,"note","检查")));
        assertEquals("请先结清退料申请 "+no,blocked.getReason());
        String voucher=stock.receive("store",id);
        assertEquals(voucher,stock.receive("store",id));
        assertFalse(stock.pending(order));
        checkBalance("WH01",7,"91.00");
        long entry=Long.parseLong(stock.labor("tech",Map.of("orderId",order,"hours",0.5)));
        stock.reviewLabor("chief",entry,Map.of("rate",60));
        assertEquals(new BigDecimal("69.00"),stock.cost(order).get("total"));
        assertEquals(false,stock.cost(order).get("confirmed"));
        orders.advance("tech","TECH",order,Map.of("action","提交完工","version",1,"note","复测"));
        orders.advance("qa","QA",order,Map.of("action","验收通过","version",2,"note","正常"));
        assertEquals(true,stock.cost(order).get("confirmed"));
        var result=(Map<?,?>)api.materials(new TestingAuthenticationToken("chief",""),30);
        assertTrue(result.containsKey("balances"));
        assertEquals(new BigDecimal("69.00"),((Map<?,?>)result.get("totals")).get("T-02 · 维修"));
    }

    @Test void changedPurchasePriceDoesNotAffectReturn(){
        int line=issue();
        inventory.receipt("store","STORE",Map.of("partCode",PART,"bin","A01","qty",5,"price",17));
        String no=stock.requestReturn("tech",Map.of("issueLineId",line,"qty",2));
        stock.receive("store",Long.parseLong(no.substring(3)));
        checkBalance("WH01",12,"176.00");
        assertEquals(new BigDecimal("39.00"),stock.cost(order).get("material"));
    }

    @Test void interWarehouseConservationAndFrozenBin(){
        db.run("update stock set qty=5 where part_code=?",PART);
        db.run("update stock_ledger set delta=5,price=13 where part_code=?",PART);
        var move=Map.<String,Object>of("fromWarehouse","WH01","fromBin","A01","toWarehouse","WH02","toBin","B01","partCode",PART,"qty",2);
        String no=stock.transfer("store",move);
        assertEquals(2,db.jdbc.queryForObject("select count(*) from stock_movement where voucher=?",Integer.class,no));
        checkBalance("WH01",3,"39.00");checkBalance("WH02",2,"26.00");
        long take=Long.parseLong(stock.startTake("store",Map.of("warehouse","WH02","bin","B01","partCode",PART)));
        assertThrows(ResponseStatusException.class,()->inventory.receipt("store","STORE",Map.of("warehouse","WH02","partCode",PART,"bin","B01","qty",1,"price",10)));
        stock.take("store","STORE","count",take,Map.of("actual",1));
        assertThrows(ResponseStatusException.class,()->stock.take("store","CHIEF","review",take,Map.of("note","兼岗")));
        stock.take("chief","CHIEF","review",take,Map.of("note","核对差异"));
        checkBalance("WH02",1,"13.00");
        String back=stock.transfer("store",Map.of("fromWarehouse","WH02","fromBin","B01","toWarehouse","WH01","toBin","A01","partCode",PART,"qty",1));
        assertNotEquals(no,back);
        checkBalance("WH02",0,"0.00");
        checkBalance("WH01",4,"52.00");
    }

    @Test void migrationChecksQuantityPriceAndRepeatability(){
        accounts.run(null);
        accounts.run(null);
        checkBalance("WH01",4,"40.00");
        assertEquals(1,db.jdbc.queryForObject("select count(*) from stock_movement where part_code=?",Integer.class,PART));
        assertThrows(ResponseStatusException.class,()->api.cost(new TestingAuthenticationToken("chief2",""),order));
    }

    @Test void missingPriceBlocksMigration(){
        db.run("update stock_ledger set price=null where part_code=?",PART);
        assertThrows(ResponseStatusException.class,()->accounts.run(null));
    }
}
