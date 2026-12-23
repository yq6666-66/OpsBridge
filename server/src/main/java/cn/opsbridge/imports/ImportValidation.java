package cn.opsbridge.imports;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import static cn.opsbridge.imports.ImportType.*;
import cn.opsbridge.imports.ImportWorkbook.Line;

final class ImportValidation {
    record Problem(String sheetName, int rowNo, String columnName, String rawValue, String reason, String suggestion) {
        List<String> report() {
            return List.of(sheetName, Integer.toString(rowNo), columnName, rawValue, reason, suggestion);
        }
    }

    private final ImportType type;
    private final JdbcTemplate db;
    private final List<Problem> problems = new ArrayList<>();
    private final Set<List<String>> keys = new HashSet<>();

    ImportValidation(ImportType type, JdbcTemplate db) {
        this.type = type;
        this.db = db;
    }

    List<Problem> inspect(List<Line> rows, boolean committing) {
        var codes = rows.stream().map(row -> row.code(type == OPENING ? 2 : 0))
                .filter(code -> !code.isBlank() && code.length() <= 50).distinct().sorted().toList();
        // Lock parts in the same order as warehouse posting. No balance is written during preview.
        String table = type == DEVICE ? "device" : "part";
        Set<String> existing = new HashSet<>(), initialized = new HashSet<>();
        if (!codes.isEmpty()) {
            String in = "(" + String.join(",", Collections.nCopies(codes.size(), "?")) + ")";
            String suffix = committing && type == OPENING ? " FOR UPDATE" : "";
            existing.addAll(db.queryForList("SELECT code FROM " + table +
                    " WHERE code IN " + in + " ORDER BY code" + suffix, String.class, codes.toArray()));
            if (type == OPENING) {
                initialized.addAll(db.queryForList("SELECT DISTINCT part_code FROM stock_ledger WHERE part_code IN " + in,
                        String.class, codes.toArray()));
                initialized.addAll(db.queryForList("SELECT DISTINCT part_code FROM stock WHERE qty <> 0 AND part_code IN " + in,
                        String.class, codes.toArray()));
            }
        }
        for (Line row : rows) {
            for (int i = 0; i < type.columns.size(); i++) {
                if (row.text(i).isEmpty()) error(row, i, "必填项为空");
                else if (type.columns.get(i).endsWith("编码")
                        && !row.code(i).matches("[A-Z0-9][A-Z0-9._-]{0,49}")) {
                    error(row, i, "编码须为 1 至 50 个英文字母、数字、点、短横线或下划线，首位为字母或数字");
                }
            }
            var key = type == OPENING ? List.of(row.code(0),row.code(1),row.code(2)) : List.of(row.code(0));
            if (!keys.add(key)) {
                error(row, type == OPENING ? 2 : 0, type == OPENING ? "同仓同料库位重复" : "本批编码重复");
            }
            if (type != OPENING && existing.contains(row.code(0))) error(row,0,"编码已存在");
            switch (type) {
                case DEVICE -> {
                    limit(row, 1, 100);
                    limit(row, 2, 100);
                    if (!row.code(3).equals("MAIN")) error(row,3,"园区编码无效");
                    if (!Set.of("A区","B区","设备间").contains(row.text(4))) error(row,4,"区域须为 A区、B区或设备间");
                    date(row,5);
                    if (!Set.of("运行","停机","检修").contains(row.text(6))) error(row,6,"使用状态须为运行、停机或检修");
                }
                case PART -> {
                    limit(row, 1, 100);
                    limit(row, 2, 50);
                    limit(row, 3, 80);
                    if (!row.text(4).equals("件")) error(row,4,"演示备件单位为件");
                }
                case OPENING -> {
                    if (!row.code(0).equals("WH01")) error(row,0,"仓库编码无效");
                    if (!Set.of("A01","A02","B01").contains(row.code(1))) error(row,1,"库位在该仓库中不存在");
                    if (!existing.contains(row.code(2))) error(row,2,"请先导入该备件档案");
                    if (initialized.contains(row.code(2))) error(row,2,"该仓备件已有余额或流水，禁止重复初始化");
                    quantity(row,3);
                    if (!row.text(4).matches("[0-9]{1,12}(\\.[0-9]{1,2})?")) error(row,4,"单价须为非负金额，最多两位小数");
                    quantity(row,5);
                    date(row,6);
                }
            }
        }
        return problems;
    }

    private void limit(Line row, int column, int length) {
        if (row.text(column).length() > length) error(row,column,"最多 " + length + " 个字符");
    }

    private void date(Line row, int column) {
        try {
            var date = LocalDate.parse(row.text(column));
            if (date.getYear() < 1000 || date.getYear() > 9999) error(row,column,"日期超出范围");
        } catch (DateTimeParseException e) {
            error(row,column,"请填写有效日期，格式 yyyy-MM-dd");
        }
    }

    private void quantity(Line row, int column) {
        if (!row.text(column).matches("[0-9]{1,9}")) error(row,column,"请填写不超过 9 位的非负整数");
    }

    private void error(Line row, int index, String reason) {
        if (row.text(index).isEmpty() && !reason.equals("必填项为空")) return;
        problems.add(new Problem(type.title,row.number(),type.columns.get(index),
                row.raw(index),reason,type.example.get(index)));
    }
}
