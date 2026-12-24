package cn.opsbridge;

import java.io.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.springframework.http.*;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import static cn.opsbridge.Db.*;

@RestController
@RequestMapping("/api/v1/reports")
class OperationsExportApi {
    private static final int LIMIT=10000;
    private static final DateTimeFormatter TIME=DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withZone(MonitorMetrics.ZONE);
    private final Db db;
    private final MonitorMetrics metrics;
    OperationsExportApi(Db db,MonitorMetrics metrics){this.db=db;this.metrics=metrics;}

    private Map<String,Object> permissions(String actor){
        var scope=db.one("""
                select role_code,auth_version,site_code,area_scope,warehouse_scope,price_access
                from staff where username=? and enabled=true
                """,actor);
        allow(Set.of("CHIEF","QA","LEAD").contains(scope.get("role_code")));
        return scope;
    }

    @GetMapping("/operations.xlsx")
    ResponseEntity<byte[]> export(Authentication auth,@RequestParam LocalDate from,@RequestParam LocalDate to,
                                   @RequestParam(defaultValue="") String area,@RequestParam String snapshot) throws IOException {
        String actor=auth.getName();
        var scope=permissions(actor);
        var report=metrics.report(actor,(String)scope.get("role_code"),from,to,area,LIMIT);
        require(snapshot.equals(report.get("snapshot")),"统计结果已变更，请刷新后重新导出");
        require((Integer)report.get("detailCount")<=LIMIT,"单次最多导出一万张工单，请缩小日期或区域范围");
        byte[] data=workbook(scope,report);
        allow(scope.equals(permissions(actor)));
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION,"attachment; filename=operations-"+from+"-"+to+".xlsx")
                .body(data);
    }

    private static void write(Sheet sheet,int index,CellStyle style,Object... values){
        Row row=sheet.createRow(index);
        for(int i=0;i<values.length;i++){
            Cell cell=row.createCell(i);
            if(style!=null)cell.setCellStyle(style);
            Object value=values[i];
            if(value instanceof Number number)cell.setCellValue(number.doubleValue());
            else if(value instanceof Instant time)cell.setCellValue(TIME.format(time));
            else if(value!=null)cell.setCellValue(value.toString());
        }
    }

    static byte[] workbook(Map<String,Object> scope,Map<String,Object> data) throws IOException {
        try(var book=new SXSSFWorkbook(100);var output=new ByteArrayOutputStream()){
            var title=book.createCellStyle();
            var font=book.createFont();
            font.setBold(true);
            font.setColor(IndexedColors.WHITE.getIndex());
            title.setFont(font);
            title.setFillForegroundColor(IndexedColors.DARK_BLUE.getIndex());
            title.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            var info=book.createSheet("统计口径");
            info.setColumnWidth(0,24*256);
            info.setColumnWidth(1,82*256);
            write(info,0,title,"OpsBridge 运营分析","故障工单 · 北京时间");
            String area=String.valueOf(data.get("area"));
            write(info,1,null,"授权范围",scope.get("site_code")+" / "+(area.isBlank()?scope.get("area_scope"):area));
            write(info,2,null,"统计区间",data.get("from")+" 至 "+data.get("to"));
            write(info,3,null,"复核时间",data.get("serverTime"));
            write(info,4,null,"报修单数",data.get("created"));
            write(info,5,null,"验收单数",data.get("accepted"));
            write(info,6,null,"审核通过故障设备数",data.get("failed"));
            write(info,7,null,"区间在管设备数",data.get("devices"));
            write(info,8,null,"故障率（%）",data.get("faultRate"));
            write(info,9,null,"平均实际维修（分）",data.get("repairMinutes"));
            write(info,10,null,"平均全程（分）",data.get("totalMinutes"));
            write(info,11,null,"修复超过 30 分钟",data.get("overdue"));
            write(info,12,null,"可见明细（单）",data.get("detailCount"));
            write(info,13,null,"区域口径","按报修时归属统计。仅列出当前仍有权访问的工单。空值表示不适用或未核定。");
            write(info,14,null,"时长口径","实际维修累计各维修段。修复截止最终提交，全程截止验收。仅统计期内验收样本。");
            write(info,15,null,"数据指纹",data.get("snapshot"));
            boolean priced=data.containsKey("cost");
            if(priced)write(info,16,null,"授权已核定总额（元）",data.get("cost"));
            var trend=book.createSheet("每日趋势");
            trend.setDefaultColumnWidth(18);
            write(trend,0,title,"日期","新增报修","通过验收");
            int i=1;
            for(Object entry:(Collection<?>)data.get("trend")){
                var bucket=(MonitorMetrics.Bucket)entry;
                write(trend,i++,null,bucket.date,bucket.created,bucket.accepted);
            }
            var details=book.createSheet("工单明细");
            details.createFreezePane(1,1);
            details.setDefaultColumnWidth(17);
            details.setColumnWidth(0,28*256);
            details.setColumnWidth(4,23*256);
            details.setColumnWidth(5,23*256);
            var columns=new LinkedHashMap<String,String>();
            columns.put("no","工单号");columns.put("deviceCode","设备编码");columns.put("area","报修区域");
            columns.put("status","当前状态");columns.put("createdAt","报修时间");columns.put("resolvedAt","验收时间");
            columns.put("response","首次响应（分）");columns.put("repair","实际维修（分）");
            columns.put("sla","修复（分）");columns.put("elapsed","全程（分）");
            if(priced){
                columns.put("material","材料（元）");columns.put("labor","人工（元）");columns.put("total","合计（元）");
            }
            write(details,0,title,columns.values().toArray());
            i=1;
            for(Object entry:(List<?>)data.get("details")){
                var row=(Map<?,?>)entry;
                write(details,i++,null,columns.keySet().stream().map(row::get).toArray());
            }
            book.write(output);
            return output.toByteArray();
        }
    }
}
