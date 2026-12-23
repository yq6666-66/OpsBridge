package cn.opsbridge.imports;

import cn.opsbridge.imports.ImportService.Batch;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/v1/imports")
@PreAuthorize("hasRole('ADMIN') or (hasRole('IMPLEMENTER') and @importAccess.active(authentication.name))")
public class ImportController {
    private final ImportService service;

    public ImportController(ImportService service) {
        this.service = service;
    }

    @GetMapping("/templates/{type}")
    public ResponseEntity<byte[]> template(@PathVariable ImportType type,
                                           @RequestParam(defaultValue="false") boolean sample) {
        return download(type.name() + (sample ? "-sample" : "-template"),
                ImportWorkbook.write(type.title,type.columns,sample ? List.of(type.example) : List.of()));
    }

    @PostMapping(value="/preview", consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    public Batch preview(Authentication user, @RequestParam ImportType templateType,
                         @RequestParam String templateVersion, @RequestParam MultipartFile file) throws IOException {
        String filename = file.getOriginalFilename();
        if (filename == null || !filename.toLowerCase(Locale.ROOT).endsWith(".xlsx")
                || file.isEmpty() || file.getSize() > ImportWorkbook.MAX_BYTES) {
            throw new IllegalArgumentException("请选择不超过 2 MiB 的 .xlsx 文件");
        }
        return service.preview(user.getName(),templateType,templateVersion,file.getBytes());
    }

    record Confirm(int version) {}

    @PostMapping("/{id}/commit")
    public Batch commit(Authentication user, @PathVariable String id, @RequestBody Confirm input) {
        return service.commit(user.getName(),id,input.version());
    }

    @GetMapping
    public List<Batch> latest(Authentication user) {
        return service.latest(user.getName());
    }

    @GetMapping("/{id}")
    public Batch detail(Authentication user, @PathVariable String id) {
        return service.detail(user.getName(),id);
    }

    @GetMapping("/{id}/errors")
    public ResponseEntity<byte[]> errors(Authentication user, @PathVariable String id) {
        return download(id+"-errors",service.errors(user.getName(),id));
    }

    @GetMapping("/{id}/export")
    public ResponseEntity<byte[]> export(Authentication user, @PathVariable String id) {
        return download(id+"-export",service.export(user.getName(),id));
    }

    private static ResponseEntity<byte[]> download(String name, byte[] data) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename(name+".xlsx").build().toString())
                .body(data);
    }
}
