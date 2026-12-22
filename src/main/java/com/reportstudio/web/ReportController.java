package com.reportstudio.web;

import com.reportstudio.model.Category;
import com.reportstudio.model.PreviewResult;
import com.reportstudio.model.ReportDetail;
import com.reportstudio.model.ReportSummary;
import com.reportstudio.model.ReportTemplate;
import com.reportstudio.service.ReportService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/reports")
public class ReportController {
    private final ReportService reports;

    public ReportController(ReportService reports) {
        this.reports = reports;
    }

    @GetMapping
    public List<ReportSummary> list() {
        return reports.list();
    }

    @GetMapping("/recycle")
    public List<ReportSummary> recycle() {
        return reports.listDeleted();
    }

    @PostMapping("/move")
    public Map<String, String> move(@RequestBody MoveRequest request) {
        reports.move(request.ids(), request.categoryId());
        return Map.of("message", "已移动");
    }

    @GetMapping("/categories")
    public List<Category> categories() {
        return reports.listCategories();
    }

    @PostMapping("/categories")
    public Category createCategory(@RequestBody CategoryRequest request) {
        return reports.createCategory(request.name(), request.parentId());
    }

    @PutMapping("/categories/{id}")
    public Category renameCategory(@PathVariable long id, @RequestBody CategoryRequest request) {
        return reports.renameCategory(id, request.name());
    }

    @DeleteMapping("/categories/{id}")
    public ResponseEntity<Void> deleteCategory(@PathVariable long id) {
        reports.deleteCategory(id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping
    public ReportDetail create(@RequestBody ReportWriteRequest request) {
        return reports.create(request.name(), request.description(), request.categoryId(), request.kind(), request.entryPath());
    }

    @GetMapping("/{id}")
    public ReportDetail get(@PathVariable long id) {
        return reports.get(id);
    }

    @PutMapping("/{id}")
    public ReportDetail update(@PathVariable long id, @RequestBody ReportWriteRequest request) {
        return reports.update(id, request.name(), request.description(), request.template(), request.kind(), request.entryPath());
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable long id) {
        reports.delete(id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{id}/restore")
    public ResponseEntity<Void> restore(@PathVariable long id) {
        reports.restore(id);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/{id}/purge")
    public ResponseEntity<Void> purge(@PathVariable long id) {
        reports.purge(id);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/{id}/periods")
    public List<String> periods(@PathVariable long id) {
        return reports.periods(id);
    }

    @PostMapping("/{id}/preview")
    public PreviewResult preview(@PathVariable long id, @RequestBody(required = false) ParamRequest request) {
        return reports.preview(id, paramsOf(request));
    }

    @GetMapping("/{id}/export")
    public ResponseEntity<byte[]> export(@PathVariable long id) {
        return excel(reports.export(id, Map.of()));
    }

    @PostMapping("/{id}/export")
    public ResponseEntity<byte[]> exportWithParams(@PathVariable long id, @RequestBody(required = false) ParamRequest request) {
        return excel(reports.export(id, paramsOf(request)));
    }

    @PostMapping("/{id}/pdf")
    public ResponseEntity<byte[]> pdf(@PathVariable long id, @RequestBody(required = false) ParamRequest request) {
        ReportService.ExportFile file = reports.pdf(id, paramsOf(request));
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + file.encodedFilename())
                .contentType(MediaType.APPLICATION_PDF)
                .body(file.bytes());
    }

    private ResponseEntity<byte[]> excel(ReportService.ExportFile file) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + file.encodedFilename())
                .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .body(file.bytes());
    }

    private static Map<String, String> paramsOf(ParamRequest request) {
        if (request == null || request.params() == null) {
            return Map.of();
        }
        return request.params();
    }

    public record ReportWriteRequest(String name, String description, ReportTemplate template, Long categoryId, String kind, String entryPath) {
    }

    public record ParamRequest(Map<String, String> params) {
    }

    public record MoveRequest(List<Long> ids, Long categoryId) {
    }

    public record CategoryRequest(String name, Long parentId) {
    }
}
