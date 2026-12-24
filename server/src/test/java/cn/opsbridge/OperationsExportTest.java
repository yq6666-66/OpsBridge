package cn.opsbridge;

import java.io.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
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
class OperationsExportTest {
    @Autowired Db db;
    @Autowired AssetLifeApi assets;
    @Autowired MonitorMetrics metrics;
    @Autowired OperationsExportApi exports;
    private final TestingAuthenticationToken chief=new TestingAuthenticationToken("chief","","ROLE_CHIEF");

    @Test void movingDoesNotRewriteOldFailuresOrTheirDenominator() throws IOException {
        LocalDate day=LocalDate.now(MonitorMetrics.ZONE).minusDays(2);
        Instant opened=day.atTime(9,0).atZone(MonitorMetrics.ZONE).toInstant();
        db.run("insert into device(code,name,model,area,status,enabled_on) values('Z-archive','巡检泵','X','历史测试区','运行',?)",day);
        db.run("""
          insert into work_order(no,device_code,description,category,status,reporter,created_at,submitted_at,resolved_at)
          values('WO-HISTORY','Z-archive','过热','其他','已验收','patrol',?,?,?)
          """,Timestamp.from(opened),Timestamp.from(opened.plusSeconds(1801)),Timestamp.from(opened.plusSeconds(1940)));
        assets.move(chief,"Z-archive","archive-0001",Map.of("revision",0,"from","历史测试区","to","B区","reason","调区验证"));
        var old=metrics.report("chief","CHIEF",day,day,"历史测试区");
        assertEquals(1,old.get("devices"));
        assertEquals(1,old.get("failed"));
        assertEquals(1,old.get("overdue"));
        var now=LocalDate.now(MonitorMetrics.ZONE).plusDays(1);
        assertEquals(0,metrics.report("chief","CHIEF",now,now,"历史测试区").get("devices"));
        assertEquals(1,metrics.report("chief","CHIEF",day,now,"历史测试区").get("devices"));
        var file=exports.export(chief,day,day,"历史测试区",(String)old.get("snapshot")).getBody();
        try(var book=new XSSFWorkbook(new ByteArrayInputStream(file))){
            var sheet=book.getSheet("工单明细");
            assertEquals("WO-HISTORY",sheet.getRow(1).getCell(0).getStringCellValue());
            assertEquals("历史测试区",sheet.getRow(1).getCell(2).getStringCellValue());
        }
        db.run("update staff set price_access=false where username='chief'");
        assertEquals(409,assertThrows(ResponseStatusException.class,
                ()->exports.export(chief,day,day,"历史测试区",(String)old.get("snapshot"))).getStatusCode().value());
    }
}
