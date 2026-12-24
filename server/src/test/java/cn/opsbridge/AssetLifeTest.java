package cn.opsbridge;

import java.math.BigDecimal;
import java.time.LocalDate;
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
class AssetLifeTest {
    @Autowired Db db;
    @Autowired AssetLifeApi api;
    private final TestingAuthenticationToken chief=new TestingAuthenticationToken("chief","","ROLE_CHIEF");

    @Test void businessDatesRoundTripAsCalendarDays(){
        String code="TEST-LIFE-DATE";
        db.run("""
            insert into device(code,name,model,area,status,enabled_on,next_due)
            values(?,'日期样本','X','A区','运行','2023-12-31','2024-02-29')
            """,code);
        api.profile(chief,code,"date-roundtrip",Map.of("serial","LIFE-DATE","start","2024-01-01",
            "warranty","2027-01-01","cost","1000","residual","100","months",36,"revision",0));
        var result=api.view(chief,code);
        var asset=(Map<?,?>) result.get("asset");
        var profile=(Map<?,?>) result.get("profile");
        assertEquals("2023-12-31",asset.get("enabled_on"));
        assertEquals("2024-02-29",asset.get("next_due"));
        assertEquals("2024-01-01",profile.get("capitalized_on"));
        assertEquals("2027-01-01",profile.get("warranty_until"));
    }

    @Test void monthlyRoundingDoesNotDriftBelowResidual() {
        var start=LocalDate.of(2024,1,31);
        var cost=new BigDecimal("100.00");
        var residual=new BigDecimal("0.01");
        assertEquals(cost,AssetLifeApi.valuation(start,start,cost,residual,7).remaining());
        assertEquals(new BigDecimal("14.28"),AssetLifeApi.valuation(start,LocalDate.of(2024,2,1),cost,residual,7).accumulated());
        assertEquals(residual,AssetLifeApi.valuation(start,start.plusYears(1),cost,residual,7).remaining());
    }

    @Test void originSurvivesMovesAndPendingOrdersBlockRelocation(){
        String code="TEST-LIFE";
        db.run("insert into device(code,name,model,area,status,enabled_on) values(?, '样本', 'X','A区','运行',current_date)",code);
        long order=db.insert("insert into work_order(no,device_code,description,category,status,reporter) values('LIFE-1',?,'报修','其他','维修中','patrol')",code);
        var body=Map.<String,Object>of("from","A区","to","B区","revision",0,"reason","检查历史");
        var refused=assertThrows(ResponseStatusException.class,()->api.move(chief,code,"move-0001",body));
        assertEquals(409,refused.getStatusCode().value());
        db.run("update work_order set status='已验收' where id=?",order);
        var first=api.move(chief,code,"move-0002",body);
        assertEquals(first,api.move(chief,code,"move-0002",body));
        long second=db.insert("insert into work_order(no,device_code,description,category,status,reporter) values('LIFE-2',?,'报修','其他','已验收','patrol')",code);
        api.move(chief,code,"move-0003",Map.of("from","B区","to","设备间","revision",first.get("id"),"reason","二次归档"));
        assertEquals("A区",db.one("select area from asset_order_origin where order_id=?",order).get("area"));
        assertEquals("B区",db.one("select area from asset_order_origin where order_id=?",second).get("area"));
    }
}
