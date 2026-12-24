package cn.opsbridge.imports;

import cn.opsbridge.OpeningPosting;
import cn.opsbridge.imports.ImportValidation.Problem;
import cn.opsbridge.imports.ImportWorkbook.Line;
import java.math.BigDecimal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class ImportService {
    static final String TEMPLATE_VERSION = "1";
    record Batch(String batchId, ImportType templateType, String templateVersion, int version,
                 String status, int rowCount, int errorCount, List<String> voucherNos, List<Problem> errors) {}
    private static final String SELECT = """
            SELECT batch_id, template_type, template_version, version, status, row_count, error_count, voucher_no
              FROM import_batch WHERE operator_name = ?
            """;

    private final JdbcTemplate db;
    private final OpeningPosting opening;
    public ImportService(JdbcTemplate db,OpeningPosting opening) {
        this.db = db;
        this.opening = opening;
    }

    private static String digest(byte[] source) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void gate(ImportType type) {
        db.queryForObject("SELECT template_type FROM import_gate WHERE template_type=? FOR UPDATE",
                String.class, type.name());
    }

    private static String state(List<Problem> errors) {
        return errors.isEmpty() ? "READY" : "INVALID";
    }

    private static int badRows(List<Problem> errors) {
        return (int) errors.stream().map(Problem::rowNo).distinct().count();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Batch preview(String actor, ImportType type, String templateVersion, byte[] source) {
        if (!TEMPLATE_VERSION.equals(templateVersion)) throw new IllegalArgumentException("请下载当前版本模板");
        var lines = ImportWorkbook.read(type,source);
        String id = "IM-" + UUID.randomUUID().toString().replace("-","");
        gate(type);
        var errors = new ImportValidation(type,db).inspect(lines,false);
        db.update("""
                UPDATE import_batch SET status='SUPERSEDED', version=version+1
                 WHERE operator_name=? AND template_type=? AND status IN ('READY','INVALID')
                """, actor,type.name());
        db.update("""
                INSERT INTO import_batch(batch_id,operator_name,template_type,template_version,file_digest,
                    content,status,version,row_count,error_count) VALUES(?,?,?,?,?,?,?,1,?,?)
                """, id,actor,type.name(),templateVersion,digest(source),source,state(errors),lines.size(),badRows(errors));
        saveErrors(id,errors);
        return detail(actor,id);
    }

    private void saveErrors(String id, List<Problem> errors) {
        if (errors.isEmpty()) return;
        db.batchUpdate("""
                INSERT INTO import_error(batch_id,sheet_name,row_no,column_name,raw_value,reason,suggestion)
                VALUES(?,?,?,?,?,?,?)
                """, errors, 200, (ps, e) -> {
            ps.setString(1,id);
            ps.setString(2,e.sheetName());
            ps.setInt(3,e.rowNo());
            ps.setString(4,e.columnName());
            ps.setString(5,e.rawValue());
            ps.setString(6,e.reason());
            ps.setString(7,e.suggestion());
        });
    }

    private Batch map(ResultSet rs, List<Problem> errors) throws SQLException {
        String receipt = rs.getString("voucher_no");
        return new Batch(rs.getString("batch_id"), ImportType.valueOf(rs.getString("template_type")),
                rs.getString("template_version"), rs.getInt("version"), rs.getString("status"),
                rs.getInt("row_count"), rs.getInt("error_count"),
                receipt == null ? List.of() : List.of(receipt), errors);
    }

    public List<Batch> latest(String actor) {
        return db.query(SELECT + " ORDER BY created_at DESC, batch_id DESC LIMIT 50",
                (rs,n) -> map(rs,List.of()),actor);
    }

    public Batch detail(String actor, String id) {
        var batches = db.query(SELECT + " AND batch_id=?", (rs,n) -> map(rs,List.of()),actor,id);
        if (batches.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"找不到可查阅的批次");
        var b = batches.getFirst();
        if (b.errorCount() == 0) return b;
        var errors = db.query("""
                SELECT sheet_name,row_no,column_name,raw_value,reason,suggestion
                  FROM import_error WHERE batch_id=? ORDER BY row_no, column_name
                """, (rs,n) -> new Problem(rs.getString(1),rs.getInt(2),rs.getString(3),
                rs.getString(4),rs.getString(5),rs.getString(6)),id);
        return new Batch(id,b.templateType(),b.templateVersion(),b.version(),b.status(),
                b.rowCount(),b.errorCount(),b.voucherNos(),errors);
    }

    private List<Line> verifiedRows(Batch batch) {
        if (!TEMPLATE_VERSION.equals(batch.templateVersion())) throw new IllegalArgumentException("请重新预检当前模板");
        return db.queryForObject("SELECT content,file_digest FROM import_batch WHERE batch_id=?", (rs,n) -> {
            byte[] content = rs.getBytes(1);
            if (!digest(content).equals(rs.getString(2))) throw new IllegalArgumentException("源文件摘要不符，已停止办理");
            return ImportWorkbook.read(batch.templateType(),content);
        },batch.batchId());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Batch commit(String actor, String id, int version) {
        gate(detail(actor,id).templateType());
        var batch = detail(actor,id);
        if (batch.status().equals("COMMITTED")) return batch;
        if (!batch.status().equals("READY") || version != batch.version()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,"批次有误或已失效，请重新核对");
        }
        var type = batch.templateType();
        var lines = verifiedRows(batch);
        var errors = new ImportValidation(type,db).inspect(lines,true);
        if (!errors.isEmpty()) {
            saveErrors(id,errors);
            db.update("UPDATE import_batch SET status='INVALID', error_count=?, version=version+1 WHERE batch_id=?",
                    badRows(errors),id);
            return detail(actor,id);
        }
        String voucher = "IN-" + id.substring(3);
        for (Line row : lines) {
            switch (type) {
                case DEVICE -> db.update("INSERT INTO device(code,name,model,area,enabled_on,status) VALUES(?,?,?,?,?,?)",
                        row.code(0),row.text(1),row.text(2),row.text(4),Date.valueOf(row.text(5)),row.text(6));
                case PART -> db.update("INSERT INTO part(code,name,category,spec,unit) VALUES(?,?,?,?,?)",
                        row.code(0),row.text(1),row.text(2),row.text(3),row.text(4));
                case OPENING -> postOpening(actor,voucher,row);
            }
        }
        if(type==ImportType.OPENING)opening.complete(lines.stream().map(row->row.code(2)).toList());
        db.update("UPDATE import_batch SET voucher_no=?, status='COMMITTED', version=version+1 WHERE batch_id=?",
                voucher,id);
        return detail(actor,id);
    }

    private void postOpening(String actor,String voucher,Line row) {
        String bin = row.code(1), part = row.code(2);
        int qty = Integer.parseInt(row.text(3)), threshold = Integer.parseInt(row.text(5));
        Integer count = db.queryForObject("SELECT COUNT(*) FROM stock WHERE part_code=? AND bin=?",Integer.class,part,bin);
        if (count == 0) db.update("INSERT INTO stock(part_code,bin,qty,threshold) VALUES(?,?,?,?)",part,bin,qty,threshold);
        else db.update("UPDATE stock SET qty=?, threshold=? WHERE part_code=? AND bin=?",qty,threshold,part,bin);
        db.update("""
                INSERT INTO stock_ledger(voucher,part_code,bin,delta,price,kind,actor)
                VALUES(?,?,?,?,?,'OPENING',?)
                """,voucher,part,bin,qty,new BigDecimal(row.text(4)),actor);
    }

    public byte[] errors(String actor,String id) {
        var batch = detail(actor,id);
        if (batch.errors().isEmpty()) throw new IllegalArgumentException("该批次没有错误记录");
        return ImportWorkbook.write("错误报告",List.of("工作表","行号","列名","原值","错误原因","修正示例"),
                batch.errors().stream().map(Problem::report).toList());
    }

    public byte[] export(String actor,String id) {
        var batch = detail(actor,id);
        if (!batch.status().equals("COMMITTED")) throw new IllegalArgumentException("仅可导出已入账批次");
        String voucher = batch.voucherNos().getFirst();
        var lines = verifiedRows(batch);
        List<String> columns = new ArrayList<>(batch.templateType().columns);
        columns.add("凭证号");
        var result = new ArrayList<List<String>>();
        if (batch.templateType() == ImportType.OPENING) {
            // Reconcile immutable postings with the original rows, not today's balance or threshold.
            var source = new HashMap<List<String>,Line>();
            for (var line : lines) source.put(List.of(line.code(2),line.code(1)),line);
            result.addAll(db.query("""
                    SELECT bin,part_code,delta,price FROM stock_ledger
                    WHERE kind='OPENING' AND voucher=? ORDER BY part_code,bin
                    """, (rs,n) -> {
                var row = source.remove(List.of(rs.getString(2),rs.getString(1)));
                var price = rs.getBigDecimal(4);
                if (row == null || rs.getInt(3) != Integer.parseInt(row.text(3))
                        || price == null || price.compareTo(new BigDecimal(row.text(4))) != 0) {
                    throw new IllegalArgumentException("批次与期初流水不一致，请核查备件、库位、数量及原价");
                }
                return List.of(row.code(0),row.code(1),row.code(2),rs.getString(3),
                        price.toPlainString(),row.text(5),row.text(6),voucher);
            }, voucher));
            if (result.size() != batch.rowCount()) throw new IllegalArgumentException("批次与期初流水数量不一致，请核查");
        } else {
            for (var line : lines) {
                var row = new ArrayList<>(line.values());
                row.set(0,line.code(0));
                row.add(voucher);
                result.add(row);
            }
        }
        return ImportWorkbook.write("批次对账",columns,result);
    }
}
