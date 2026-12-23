package cn.opsbridge.imports;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.ss.util.NumberToTextConverter;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

final class ImportWorkbook {
    static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final int MAX_ROWS = 1000;

    record Line(int number, List<String> values) {
        String raw(int index) { return values.get(index); }
        String text(int index) { return raw(index).strip(); }
        String code(int index) { return text(index).toUpperCase(Locale.ROOT); }
    }

    private ImportWorkbook() {}

    static List<Line> read(ImportType type, byte[] source) {
        if (source.length == 0 || source.length > MAX_BYTES) {
            throw new IllegalArgumentException("请选择不超过 2 MiB 的 .xlsx 文件");
        }
        try {
            checkPackage(source);
            try (var book = new XSSFWorkbook(new ByteArrayInputStream(source))) {
                if (book.getNumberOfSheets() != 1 || book.isMacroEnabled() || !book.getExternalLinksTable().isEmpty()) {
                    throw new IllegalArgumentException("模板仅支持单工作表，不得含宏或外部链接");
                }
                Sheet sheet = book.getSheetAt(0);
                if (!type.title.equals(sheet.getSheetName()) || sheet.getRow(0) == null
                        || !values(sheet.getRow(0), type).equals(type.columns)) {
                    throw new IllegalArgumentException("工作表名称或列标题与所选模板不一致，请重新下载模板");
                }
                if (sheet.getLastRowNum() > MAX_ROWS) {
                    throw new IllegalArgumentException("单批最多 1000 行，请拆分文件");
                }
                var lines = new ArrayList<Line>();
                for (Row row : sheet) {
                    if (row.getRowNum() == 0) continue;
                    var fields = values(row, type);
                    if (fields.stream().anyMatch(s -> !s.isBlank())) {
                        lines.add(new Line(row.getRowNum() + 1, fields));
                    }
                }
                if (lines.isEmpty()) throw new IllegalArgumentException("模板中没有数据行");
                return lines;
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw new IllegalArgumentException("无法读取文件，请使用未加密的原始 .xlsx 模板");
        }
    }

    private static void checkPackage(byte[] source) throws IOException {
        int count = 0;
        long total = 0;
        byte[] buffer = new byte[8192];
        try (var zip = new ZipInputStream(new ByteArrayInputStream(source))) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null;) {
                String name = entry.getName().toLowerCase(Locale.ROOT);
                if (++count > 120 || name.endsWith(".bin") || name.startsWith("xl/embeddings/")
                        || name.startsWith("xl/externallinks/") || name.startsWith("xl/macrosheets/")) {
                    throw new IllegalArgumentException("不支持宏、嵌入对象、外部链接或过多文件部件");
                }
                for (int len; (len = zip.read(buffer)) != -1;) {
                    total += len;
                    if (total > 12 * 1024 * 1024) throw new IllegalArgumentException("工作簿解压后超过 12 MiB");
                }
            }
        }
        if (count == 0) throw new IllegalArgumentException("仅接受 .xlsx 格式文件");
    }

    private static List<String> values(Row row, ImportType type) {
        if (row.getLastCellNum() > type.columns.size()) {
            throw new IllegalArgumentException("第 " + (row.getRowNum()+1) + " 行超出模板列数");
        }
        var result = new ArrayList<String>();
        for (int i = 0; i < type.columns.size(); i++) {
            Cell cell = row.getCell(i);
            String value = cell == null ? "" : switch (cell.getCellType()) {
                case BLANK -> "";
                case STRING -> cell.getStringCellValue();
                case NUMERIC -> {
                    if (type.columns.get(i).endsWith("编码")) {
                        throw new IllegalArgumentException("第 " + (row.getRowNum()+1) + " 行编码须使用文本格式，以保留前导零");
                    }
                    yield DateUtil.isCellDateFormatted(cell)
                            ? cell.getLocalDateTimeCellValue().toLocalDate().toString()
                            : NumberToTextConverter.toText(cell.getNumericCellValue());
                }
                default -> throw new IllegalArgumentException("第 " + (row.getRowNum()+1) + " 行含公式或不支持的单元格");
            };
            if (value.length() > 300) throw new IllegalArgumentException("单元格内容最多 300 字符");
            result.add(value);
        }
        return result;
    }

    static byte[] write(String name, List<String> columns, List<List<String>> rows) {
        try (var book = new XSSFWorkbook(); var output = new ByteArrayOutputStream()) {
            Sheet sheet = book.createSheet(name);
            var text = book.createCellStyle();
            text.setDataFormat(book.createDataFormat().getFormat("@"));
            var header = book.createCellStyle();
            header.setFillForegroundColor(IndexedColors.DARK_TEAL.getIndex());
            header.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            var font = book.createFont();
            font.setBold(true);
            font.setColor(IndexedColors.WHITE.getIndex());
            header.setFont(font);
            for (int i = 0; i < columns.size(); i++) {
                int width = switch (columns.get(i)) {
                    case "错误原因","修正示例","原值","凭证号" -> 46;
                    default -> 24;
                };
                sheet.setColumnWidth(i, width * 256);
                sheet.setDefaultColumnStyle(i, text);
            }
            writeLine(sheet.createRow(0), columns, header);
            for (int i = 0; i < rows.size(); i++) writeLine(sheet.createRow(i+1), rows.get(i), text);
            sheet.createFreezePane(0,1);
            if (!rows.isEmpty()) sheet.setAutoFilter(new CellRangeAddress(0, rows.size(), 0, columns.size()-1));
            book.write(output);
            return output.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("无法生成工作簿",e);
        }
    }

    private static void writeLine(Row row, List<String> fields, CellStyle style) {
        row.setHeightInPoints(23);
        for (int i = 0; i < fields.size(); i++) {
            var cell = row.createCell(i, CellType.STRING);
            cell.setCellStyle(style);
            cell.setCellValue(fields.get(i));
        }
    }
}
