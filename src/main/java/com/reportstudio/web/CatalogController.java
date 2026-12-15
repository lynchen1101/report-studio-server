package com.reportstudio.web;

import com.reportstudio.model.Dataset;
import com.reportstudio.model.DatasourceView;
import com.reportstudio.query.QueryResult;
import com.reportstudio.service.StudioCatalogService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class CatalogController {
    private final StudioCatalogService catalog;

    public CatalogController(StudioCatalogService catalog) {
        this.catalog = catalog;
    }

    @GetMapping("/datasources")
    public List<DatasourceView> listDatasources() {
        return catalog.listDatasources();
    }

    @PostMapping("/datasources")
    public DatasourceView createDatasource(@RequestBody DatasourceWriteRequest request) {
        return catalog.createDatasource(request.name(), request.jdbcUrl(), request.username(), request.password(), request.driverClass());
    }

    @PutMapping("/datasources/{id}")
    public DatasourceView updateDatasource(@PathVariable long id, @RequestBody DatasourceWriteRequest request) {
        return catalog.updateDatasource(id, request.name(), request.jdbcUrl(), request.username(), request.password(), request.driverClass());
    }

    @DeleteMapping("/datasources/{id}")
    public ResponseEntity<Void> deleteDatasource(@PathVariable long id) {
        catalog.deleteDatasource(id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/datasources/{id}/test")
    public Map<String, String> testDatasource(@PathVariable long id) {
        catalog.testDatasource(id);
        return Map.of("message", "连接成功");
    }

    @PostMapping("/datasources/test")
    public Map<String, String> testNewDatasource(@RequestBody DatasourceWriteRequest request) {
        catalog.testDatasource(request.jdbcUrl(), request.username(), request.password(), request.driverClass());
        return Map.of("message", "连接成功");
    }

    @GetMapping("/datasources/{id}/tables")
    public List<String> tables(@PathVariable long id) {
        return catalog.tables(id);
    }

    @GetMapping("/datasources/{id}/columns")
    public List<String> columns(@PathVariable long id, @RequestParam String table) {
        return catalog.columns(id, table);
    }

    @GetMapping("/datasets")
    public List<Dataset> listDatasets() {
        return catalog.listDatasets();
    }

    @GetMapping("/reports/{reportId}/datasets")
    public List<Dataset> listReportDatasets(@PathVariable long reportId) {
        return catalog.listForReport(reportId);
    }

    @GetMapping("/reports/{reportId}/datasets/available")
    public List<Dataset> listAvailableDatasets(@PathVariable long reportId) {
        return catalog.listOutsideReport(reportId);
    }

    @PostMapping("/reports/{reportId}/datasets")
    public Dataset attachDataset(@PathVariable long reportId, @RequestBody DatasetLinkRequest request) {
        return catalog.attachDataset(reportId, request.datasetId());
    }

    @DeleteMapping("/reports/{reportId}/datasets/{datasetId}")
    public ResponseEntity<Void> detachDataset(@PathVariable long reportId, @PathVariable long datasetId) {
        catalog.detachDataset(reportId, datasetId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/reports/{reportId}/datasets/copy")
    public ResponseEntity<Void> copyDatasets(@PathVariable long reportId, @RequestBody DatasetCopyRequest request) {
        catalog.copyDatasets(reportId, request.fromId());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/datasets")
    public Dataset createDataset(@RequestBody DatasetWriteRequest request) {
        return catalog.createDataset(request.name(), request.datasourceId(), request.sql(), request.kind(), request.reportId());
    }

    @PutMapping("/datasets/{id}")
    public Dataset updateDataset(@PathVariable long id, @RequestBody DatasetWriteRequest request) {
        return catalog.updateDataset(id, request.name(), request.datasourceId(), request.sql(), request.kind());
    }

    @DeleteMapping("/datasets/{id}")
    public ResponseEntity<Void> deleteDataset(@PathVariable long id) {
        catalog.deleteDataset(id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/datasets/{id}/run")
    public QueryResult runDataset(@PathVariable long id,
                                  @RequestParam Map<String, String> queryParams,
                                  @RequestBody(required = false) Map<String, Object> body) {
        Map<String, String> params = new LinkedHashMap<>();
        if (body != null) {
            body.forEach((key, value) -> params.put(key, value == null ? null : String.valueOf(value)));
        }
        if (queryParams != null) {
            params.putAll(queryParams);
        }
        return catalog.runDataset(id, params);
    }

    public record DatasourceWriteRequest(String name, String jdbcUrl, String username, String password, String driverClass) {
    }

    public record DatasetWriteRequest(String name, Long datasourceId, String sql, String kind, Long reportId) {
    }

    public record DatasetLinkRequest(long datasetId) {
    }

    public record DatasetCopyRequest(long fromId) {
    }
}
