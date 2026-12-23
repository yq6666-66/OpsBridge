package cn.opsbridge.imports;

import java.util.List;

public enum ImportType {
    DEVICE("设备", List.of("设备编码","设备名称","型号","园区编码","区域","启用日期","使用状态"),
            List.of("P-IMP01","循环水泵","QW-80","MAIN","A区","2026-12-23","运行")),
    PART("备件", List.of("备件编码","备件名称","类别","规格","单位"),
            List.of("SP-IMP01","密封圈","密封件","DN50","件")),
    OPENING("期初库存", List.of("仓库编码","库位编码","备件编码","期初数量","期初单价","预警下限","期初日期"),
            List.of("WH01","A01","SP-IMP01","3","10.00","2","2026-12-23"));

    final String title;
    final List<String> columns;
    final List<String> example;

    ImportType(String title, List<String> columns, List<String> example) {
        this.title = title;
        this.columns = columns;
        this.example = example;
    }
}
