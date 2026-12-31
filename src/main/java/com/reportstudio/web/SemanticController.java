package com.reportstudio.web;

import com.reportstudio.ask.SemanticAdminService;
import com.reportstudio.ask.AskExploreService;
import com.reportstudio.query.SchemaCatalogService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/semantic")
public class SemanticController {
    private final SemanticAdminService semantic;
    private final SchemaCatalogService schemas;
    private final AskExploreService explore;

    public SemanticController(SemanticAdminService semantic, SchemaCatalogService schemas,
                              AskExploreService explore) {
        this.semantic = semantic;
        this.schemas = schemas;
        this.explore = explore;
    }

    @GetMapping("/overview")
    public Map<String, Object> overview() {
        return semantic.overview();
    }

    @GetMapping("/metrics")
    public List<Map<String, Object>> metrics(@RequestParam(required = false) String status,
                                             @RequestParam(required = false) String domain,
                                             @RequestParam(required = false) String q) {
        return semantic.listMetrics(status, domain, q);
    }

    @PostMapping("/metrics")
    public Map<String, Object> create(@RequestBody Map<String, Object> request) {
        return semantic.createMetric(request);
    }

    @GetMapping("/metrics/{id}")
    public Map<String, Object> detail(@PathVariable String id) {
        return semantic.metricDetail(id);
    }

    @PutMapping("/metrics/{id}")
    public Map<String, Object> save(@PathVariable String id, @RequestBody Map<String, Object> request) {
        return semantic.saveDraft(id, request);
    }

    @DeleteMapping("/metrics/{id}")
    public void delete(@PathVariable String id) {
        semantic.deleteDraft(id);
    }

    @PostMapping("/metrics/{id}/revise")
    public Map<String, Object> revise(@PathVariable String id) {
        return semantic.revise(id);
    }

    @PostMapping("/metrics/{id}/disable")
    public Map<String, Object> disable(@PathVariable String id) {
        return semantic.disable(id);
    }

    @PostMapping("/metrics/{id}/enable")
    public Map<String, Object> enable(@PathVariable String id) {
        return semantic.enable(id);
    }

    @GetMapping("/glossary")
    public Map<String, Object> glossary() {
        return semantic.glossary();
    }

    @PutMapping("/glossary")
    public Map<String, Object> saveGlossary(@RequestBody Map<String, Object> request) {
        return semantic.saveGlossary(request);
    }

    @PostMapping("/glossary/validate")
    public Map<String, Object> validateGlossary() {
        return semantic.validateGlossary();
    }

    @PostMapping("/glossary/publish")
    public Map<String, Object> publishGlossary() {
        return semantic.publishGlossary();
    }

    @GetMapping("/metadata")
    public Map<String, Object> metadata() {
        return semantic.metadata();
    }

    @GetMapping("/metadata/catalog")
    public Map<String, Object> metadataCatalog(@RequestParam long datasourceId) {
        return explore.metadataCatalog(datasourceId);
    }

    @GetMapping("/metadata/catalog/tables")
    public Map<String, Object> metadataTables(@RequestParam long datasourceId,
                                              @RequestParam String schema,
                                              @RequestParam(required = false) String q) {
        return schemas.tables(datasourceId, schema, q);
    }

    @GetMapping("/metadata/catalog/table")
    public Map<String, Object> metadataTable(@RequestParam long datasourceId,
                                             @RequestParam String schema,
                                             @RequestParam String table) {
        return schemas.table(datasourceId, schema, table);
    }

    @PutMapping("/metadata")
    public Map<String, Object> saveMetadata(@RequestBody Map<String, Object> request) {
        return semantic.saveMetadata(request);
    }

    @PostMapping("/metadata/validate")
    public Map<String, Object> validateMetadata() {
        return semantic.validateMetadata();
    }

    @PostMapping("/metadata/publish")
    public Map<String, Object> publishMetadata() {
        return semantic.publishMetadata();
    }

    @GetMapping("/published")
    public Map<String, Object> published(@RequestParam(required = false) String version,
                                         @RequestParam(defaultValue = "false") boolean compact) {
        return compact ? semantic.publishedCatalogForAgent(version) : semantic.publishedCatalog(version);
    }

    @GetMapping("/published/metrics/{id}")
    public Map<String, Object> publishedMetric(@PathVariable String id,
                                               @RequestParam(required = false) String version) {
        return semantic.publishedMetric(id, version);
    }

    @GetMapping("/published/examples/{exampleId}")
    public Map<String, Object> publishedExample(@PathVariable String exampleId,
                                                @RequestParam(required = false) String version) {
        return semantic.publishedExample(exampleId, version);
    }

    @PostMapping("/published/compile")
    public Map<String, Object> publishedCompile(@RequestBody Map<String, Object> request) {
        return semantic.compilePublished(request);
    }

    @PostMapping("/published/query")
    public Map<String, Object> publishedQuery(@RequestBody Map<String, Object> request) {
        return semantic.queryPublished(request);
    }

    @PostMapping("/metrics/{id}/validate")
    public Map<String, Object> validate(@PathVariable String id) {
        return semantic.validate(id);
    }

    @PostMapping("/metrics/{id}/examples/{exampleId}/compile")
    public Map<String, Object> compile(@PathVariable String id, @PathVariable String exampleId) {
        return semantic.compileExample(id, exampleId);
    }

    @PostMapping("/metrics/{id}/examples/{exampleId}/preview")
    public Map<String, Object> preview(@PathVariable String id, @PathVariable String exampleId) {
        return semantic.previewExample(id, exampleId);
    }

    @PostMapping("/metrics/{id}/publish")
    public Map<String, Object> publish(@PathVariable String id) {
        return semantic.publish(id);
    }

    @GetMapping("/releases")
    public List<Map<String, Object>> releases() {
        return semantic.releases();
    }

    @GetMapping("/releases/{version}")
    public Map<String, Object> release(@PathVariable String version) {
        return semantic.releaseDetail(version);
    }

    @PostMapping("/releases/{version}/rollback")
    public Map<String, Object> rollback(@PathVariable String version) {
        return semantic.rollback(version);
    }
}
