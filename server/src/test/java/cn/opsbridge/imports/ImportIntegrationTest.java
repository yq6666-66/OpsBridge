package cn.opsbridge.imports;

import static cn.opsbridge.imports.ImportType.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@SpringBootTest
@ActiveProfiles("test")
@WithMockUser(username="admin",roles="ADMIN")
@Transactional(isolation=Isolation.READ_COMMITTED)
class ImportIntegrationTest {
    @Autowired ImportController api;
    @Autowired JdbcTemplate db;

    private Authentication user() {
        return SecurityContextHolder.getContext().getAuthentication();
    }

    private ImportService.Batch preview(ImportType type, List<List<String>> rows) throws Exception {
        var bytes = ImportWorkbook.write(type.title,type.columns,rows);
        return api.preview(user(),type,"1",new MockMultipartFile("file","data.xlsx",null,bytes));
    }

    private ImportService.Batch commit(ImportService.Batch batch) {
        return api.commit(user(),batch.batchId(),new ImportController.Confirm(batch.version()));
    }

    @Test
    void multiBinOpeningIsValuedBeforeFirstWarehouseRead() throws Exception {
        commit(preview(PART,List.of(PART.example)));
        var twoBins=preview(OPENING,List.of(OPENING.example,
                List.of("WH01","B01","SP-IMP01","2","13.00","1","2026-12-23")));
        var posted=commit(twoBins);
        assertEquals("COMMITTED",posted.status());
        assertEquals(posted,commit(twoBins));
        String voucher=posted.voucherNos().getFirst();
        assertEquals(2,db.queryForObject("select count(*) from stock_movement where voucher=?",Integer.class,voucher));
        assertEquals(56,db.queryForObject("select sum(amount) from stock_movement where voucher=?",Integer.class,voucher));
        assertEquals(5,db.queryForObject("select qty from stock_book where warehouse='WH01' and part_code='SP-IMP01'",Integer.class));
        assertEquals(56,db.queryForObject("select amount from stock_book where warehouse='WH01' and part_code='SP-IMP01'",Integer.class));
    }

    @Test
    void duplicateCodesBlockBothMasterDataImports() throws Exception {
        for (var type : List.of(DEVICE,PART)) {
            var normalizedDuplicate = new ArrayList<>(type.example);
            normalizedDuplicate.set(0," "+type.example.getFirst().toLowerCase()+" ");
            var batch = preview(type,List.of(type.example, normalizedDuplicate));
            assertEquals("INVALID",batch.status());
            assertEquals(3,batch.errors().getFirst().rowNo());
            assertTrue(batch.errors().getFirst().reason().contains("重复"));
            byte[] report = api.errors(user(),batch.batchId()).getBody();
            try (var book = new XSSFWorkbook(new ByteArrayInputStream(report))) {
                var row = book.getSheetAt(0).getRow(1);
                assertEquals(type.title,row.getCell(0).getStringCellValue());
                assertEquals(normalizedDuplicate.getFirst(),row.getCell(3).getStringCellValue());
            }
            assertThrows(ResponseStatusException.class,() -> commit(batch));
        }
    }

    @Test
    void sixRowOpeningReportAndRetryMatchWarehouseLedger() throws Exception {
        List<List<String>> parts = new ArrayList<>(), rows = new ArrayList<>();
        for (int i=1;i<=6;i++) {
            String code = "T07-"+i;
            parts.add(List.of(code,"密封圈","密封件","DN50","件"));
            rows.add(List.of("WH01","A01",code,"3","10.00","2","2026-12-23"));
        }
        assertEquals("COMMITTED",commit(preview(PART,parts)).status());
        var invalid = new ArrayList<>(rows);
        invalid.set(1,List.of("WH01","A01","T07-2","-1","10.00","2","2026-12-23"));
        invalid.set(4,List.of("WH01","A-09","T07-5","3","10.00","2","2026-12-23"));
        var first = preview(OPENING,invalid);
        assertEquals(6,first.rowCount());
        assertEquals(2,first.errorCount());
        assertEquals(List.of(3,6),first.errors().stream().map(ImportValidation.Problem::rowNo).toList());
        assertEquals(0,db.queryForObject("SELECT count(*) FROM stock_ledger WHERE part_code LIKE 'T07-%'",Integer.class));

        var next = preview(OPENING,rows);
        assertEquals("SUPERSEDED",api.detail(user(),first.batchId()).status());
        assertEquals("READY",next.status());
        var saved = commit(next);
        assertEquals("COMMITTED",saved.status());
        assertEquals(saved,api.detail(user(),next.batchId()));
        assertEquals(saved,commit(next));
        String voucher = saved.voucherNos().getFirst();
        assertEquals(6,db.queryForObject("SELECT count(*) FROM stock_ledger WHERE voucher=?",Integer.class,voucher));
        assertEquals(18,db.queryForObject("SELECT sum(delta) FROM stock_ledger WHERE voucher=?",Integer.class,voucher));
        assertEquals(18,db.queryForObject("SELECT sum(qty) FROM stock WHERE part_code LIKE 'T07-%'",Integer.class));

        try (var book = new XSSFWorkbook(new ByteArrayInputStream(api.export(user(),next.batchId()).getBody()))) {
            var sheet = book.getSheetAt(0);
            assertEquals(6,sheet.getLastRowNum());
            for (int i=1;i<=6;i++) {
                assertEquals("WH01",sheet.getRow(i).getCell(0).getStringCellValue());
                assertEquals("A01",sheet.getRow(i).getCell(1).getStringCellValue());
                assertEquals("T07-"+i,sheet.getRow(i).getCell(2).getStringCellValue());
                assertEquals("3",sheet.getRow(i).getCell(3).getStringCellValue());
                assertEquals(voucher,sheet.getRow(i).getCell(7).getStringCellValue());
            }
        }
        assertEquals(6,preview(OPENING,rows).errorCount());
    }

    @Test
    void invalidWarehouseAndPermissionLossPreventPostingAndDownload() throws Exception {
        commit(preview(PART,List.of(PART.example)));
        var row = new ArrayList<>(OPENING.example);
        row.set(0,"UNKNOWN");
        var invalid = preview(OPENING,List.of(row));
        assertEquals("仓库编码",invalid.errors().getFirst().columnName());
        var valid = preview(OPENING,List.of(OPENING.example));
        assertEquals("READY",valid.status());
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                "admin","", AuthorityUtils.createAuthorityList("ROLE_VIEWER")));
        assertThrows(AccessDeniedException.class,() -> commit(valid));
        assertThrows(AccessDeniedException.class,() -> api.errors(user(),invalid.batchId()));
        assertEquals(0,db.queryForObject("SELECT count(*) FROM stock_ledger WHERE part_code='SP-IMP01'",Integer.class));
    }

    @Test
    void revalidationPreventsStaleOpeningAndKeepsStockUnchanged() throws Exception {
        commit(preview(PART,List.of(PART.example)));
        var ready = preview(OPENING,List.of(OPENING.example));
        db.update("INSERT INTO stock(part_code,bin,qty,threshold) VALUES('SP-IMP01','B01',8,2)");
        assertEquals("INVALID",commit(ready).status());
        assertEquals(8,db.queryForObject("SELECT sum(qty) FROM stock WHERE part_code='SP-IMP01'",Integer.class));
    }

    @Test
    void formulaAndWrongFileTypeAreRejectedButReportTextIsLiteral() throws Exception {
        var bytes = api.template(DEVICE,true).getBody();
        assertEquals(DEVICE.example,ImportWorkbook.read(DEVICE,bytes).getFirst().values());
        try (var book = new XSSFWorkbook(new ByteArrayInputStream(bytes)); var out = new ByteArrayOutputStream()) {
            book.getSheetAt(0).getRow(1).getCell(1).setCellFormula("1+2");
            book.write(out);
            assertThrows(IllegalArgumentException.class,() -> ImportWorkbook.read(DEVICE,out.toByteArray()));
        }
        assertThrows(IllegalArgumentException.class,() -> api.preview(user(),PART,"1",
                new MockMultipartFile("file","data.xls",null,bytes)));
        var bad = new ArrayList<>(DEVICE.example);
        bad.set(0,"=1+1");
        var batch = preview(DEVICE,List.of(bad));
        try (var book = new XSSFWorkbook(new ByteArrayInputStream(api.errors(user(),batch.batchId()).getBody()))) {
            assertEquals(CellType.STRING,book.getSheetAt(0).getRow(1).getCell(3).getCellType());
        }
    }
}
