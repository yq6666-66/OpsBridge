package cn.opsbridge.imports;

import java.util.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

/** Convert only the chosen Excel text columns. Reuse the normal validation and commit path. */
@RestController
@RequestMapping("/api/v1/implementation/mapping")
@PreAuthorize("hasRole('ADMIN') or (hasRole('IMPLEMENTER') and @importAccess.active(authentication.name))")
public class ImportMappingController {
    private final ImportService imports;
    public ImportMappingController(ImportService imports) { this.imports=imports; }

    @GetMapping
    public Map<ImportType,List<String>> fields(){
        Map<ImportType,List<String>> fields=new EnumMap<>(ImportType.class);
        for(var type:ImportType.values())fields.put(type,type.columns);
        return fields;
    }

    record Mapping(ImportType type,List<String> sourceHeaders,List<List<String>> rows){}

    @PostMapping
    public ImportService.Batch preview(Authentication user,@RequestBody Mapping data){
        var type=data.type();
        var columns=data.sourceHeaders();
        if(type==null || columns==null || columns.size()!=type.columns.size() ||
           columns.stream().anyMatch(c->c==null || c.isBlank() || c.length()>100) ||
           columns.stream().map(String::strip).distinct().count()!=columns.size())
            throw new IllegalArgumentException("请为每个目标字段选择不同的来源列");
        if(data.rows()==null || data.rows().isEmpty() || data.rows().size()>1000)
            throw new IllegalArgumentException("请复制 1 至 1000 行数据");
        for(var line:data.rows()){
            if(line==null || line.size()!=columns.size() || line.stream().allMatch(s->s==null||s.isBlank())
                    || line.stream().anyMatch(s->s==null || s.length()>300 || s.chars().anyMatch(Character::isISOControl)))
                throw new IllegalArgumentException("数据行须完整且非空，单元格最多 300 字，不支持多行内容");
        }
        var workbook=ImportWorkbook.write(type.title,type.columns,data.rows());
        return imports.preview(user.getName(),type,ImportService.TEMPLATE_VERSION,workbook);
    }
}
