package com.reportstudio.ask;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.reportstudio.crypto.PasswordCipher;
import com.reportstudio.model.Datasource;
import com.reportstudio.observability.AskMetrics;
import com.reportstudio.query.QueryResult;
import com.reportstudio.query.QueryService;
import com.reportstudio.query.SchemaCatalogService;
import com.reportstudio.repo.DatasourceRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AskExploreServiceSecurityTest {
    private SemanticAdminService semantic;
    private SchemaCatalogService schemas;
    private QueryService queryService;
    private DatasourceRepository datasources;
    private PasswordCipher cipher;
    private LlmClient llm;
    private AskRetrieveService retrieve;
    private AskExploreService service;

    @BeforeEach
    void setUp() {
        semantic = mock(SemanticAdminService.class);
        schemas = mock(SchemaCatalogService.class);
        queryService = mock(QueryService.class);
        datasources = mock(DatasourceRepository.class);
        cipher = mock(PasswordCipher.class);
        llm = mock(LlmClient.class);
        retrieve = mock(AskRetrieveService.class);
        when(semantic.publishedCatalog("3.0.7")).thenReturn(catalog());
        when(schemas.listColumns(2L)).thenReturn(List.of(
                Map.of("schema", "dwd", "table", "t", "column", "tenant_id", "comment", "租户"),
                Map.of("schema", "dwd", "table", "free_table", "column", "amount", "comment", "金额")
        ));
        when(llm.enabled()).thenReturn(false);
        Datasource source = new Datasource(2L, "demo", "jdbc:postgresql://example/db", "user", "enc", "org.postgresql.Driver");
        when(datasources.findById(2L)).thenReturn(Optional.of(source));
        when(cipher.decrypt("enc")).thenReturn("password");
        when(queryService.query(anyString(), anyString(), anyString(), anyString(), anyString(), anyMap(), anyInt()))
                .thenReturn(new QueryResult(
                        List.of("tenant_id"),
                        List.of(Map.of("tenant_id", "t1")),
                        false
                ));
        AskQueryContext.apply(null, null, "3.0.7");
        service = new AskExploreService(
                semantic,
                schemas,
                queryService,
                datasources,
                cipher,
                llm,
                new ObjectMapper(),
                retrieve,
                new AskPreviewStore(),
                mock(AskMetrics.class)
        );
    }

    @AfterEach
    void tearDown() {
        AskQueryContext.clear();
    }

    @Test
    void rejectsTenantTableWithoutMatchingTenantPredicate() {
        assertThrows(IllegalArgumentException.class,
                () -> service.preview("SELECT * FROM dwd.t LIMIT 5"));
        assertThrows(IllegalArgumentException.class,
                () -> service.preview("SELECT * FROM dwd.t WHERE tenant_id = 'other' LIMIT 5"));
        assertThrows(IllegalArgumentException.class,
                () -> service.preview("SELECT * FROM dwd.t WHERE tenant_id = 999 LIMIT 5"));
    }

    @Test
    void allowsNonTenantTableWithoutPredicate() {
        Map<String, Object> preview = service.preview("SELECT * FROM dwd.free_table LIMIT 5");
        assertNotNull(preview.get("previewId"));
    }

    @Test
    void confirmRequiresMatchingPreviewAndConsumesItOnce() {
        String sql = "SELECT tenant_id FROM dwd.t WHERE tenant_id = 't1' LIMIT 5";
        Map<String, Object> preview = service.preview(sql);
        String previewId = String.valueOf(preview.get("previewId"));
        assertNotNull(preview.get("previewId"));

        assertThrows(IllegalArgumentException.class,
                () -> service.confirm("q", sql.replace("LIMIT 5", "LIMIT 6"), "3.0.7", previewId));

        Map<String, Object> confirmed = service.confirm("q", sql, "3.0.7", previewId);
        assertEquals(true, confirmed.get("matched"));
        assertEquals(false, confirmed.get("certified"));
        assertEquals(1, confirmed.get("rowCount"));
        verify(queryService, times(1))
                .query(anyString(), anyString(), anyString(), anyString(), anyString(), anyMap(), anyInt());

        assertThrows(IllegalArgumentException.class,
                () -> service.confirm("q", sql, "3.0.7", previewId));
    }

    @Test
    void strictGuardBlocksDangerousExplorationSql() {
        assertThrows(IllegalArgumentException.class,
                () -> service.preview("SELECT pg_sleep(1)"));
        assertThrows(IllegalArgumentException.class,
                () -> service.preview("SELECT * FROM pg_catalog.pg_class"));
    }

    @Test
    void usesConfiguredTenantColumnFromMetadataTables() {
        Map<String, Object> catalog = catalog();
        @SuppressWarnings("unchecked")
        Map<String, Object> metadata = (Map<String, Object>) catalog.get("metadata");
        metadata.put("tables", List.of(Map.of(
                "schema", "dwd",
                "name", "t",
                "tenantColumn", "org_id",
                "periodColumn", "",
                "snapshotColumn", "",
                "periodKind", "date-range",
                "sensitiveColumns", List.of()
        )));
        when(semantic.publishedCatalog("3.0.7")).thenReturn(catalog);

        Map<String, Object> preview = service.preview("SELECT * FROM dwd.t WHERE org_id = 't1' LIMIT 5");

        assertNotNull(preview.get("previewId"));
        assertThrows(IllegalArgumentException.class,
                () -> service.preview("SELECT * FROM dwd.t WHERE tenant_id = 't1' LIMIT 5"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void filtersSensitiveColumnsConfiguredInMetadataTables() {
        Map<String, Object> catalog = catalog();
        Map<String, Object> metadata = (Map<String, Object>) catalog.get("metadata");
        metadata.put("tables", List.of(Map.of(
                "schema", "dwd",
                "name", "free_table",
                "tenantColumn", "",
                "periodColumn", "",
                "snapshotColumn", "",
                "periodKind", "date-range",
                "sensitiveColumns", List.of("secret")
        )));
        when(semantic.publishedCatalog("3.0.7")).thenReturn(catalog);
        when(queryService.query(anyString(), anyString(), anyString(), anyString(), anyString(), anyMap(), anyInt()))
                .thenReturn(new QueryResult(
                        List.of("tenant_id", "amount", "secret"),
                        List.of(Map.of("tenant_id", "t1", "amount", 3, "secret", "hidden")),
                        false
                ));

        Map<String, Object> result = service.query(
                "SELECT tenant_id, amount, secret FROM dwd.free_table LIMIT 5", Map.of());

        assertEquals(List.of("tenant_id", "amount"), result.get("columns"));
        assertEquals(1, result.get("rowCount"));
        Map<String, Object> row = ((List<Map<String, Object>>) result.get("rows")).get(0);
        assertEquals(false, row.containsKey("secret"));
    }

    @Test
    void reportQueryOnlyAllowsReviewedTablesAndExecutesWithoutPreview() {
        Map<String, Object> catalog = catalog();
        @SuppressWarnings("unchecked")
        Map<String, Object> metadata = (Map<String, Object>) catalog.get("metadata");
        metadata.put("tables", List.of(Map.of(
                "schema", "themetis_data",
                "name", "project_planning_summary_data",
                "tenantColumn", "tenant_id",
                "periodColumn", "planning_period_code",
                "snapshotColumn", "",
                "periodKind", "planning",
                "sensitiveColumns", List.of()
        )));
        when(semantic.publishedCatalog("3.0.7")).thenReturn(catalog);

        String sql = "WITH p AS (SELECT tenant_id FROM themetis_data.project_planning_summary_data "
                + "WHERE tenant_id = 't1') SELECT * FROM p LIMIT 5";
        Map<String, Object> result = service.queryReport(sql, Map.of());

        assertEquals("report_query", result.get("kind"));
        assertEquals(true, result.get("matched"));
        assertEquals(false, result.get("certified"));
        assertEquals(false, Boolean.TRUE.equals(result.get("needsSqlConfirm")));
        assertEquals("t1", result.get("tenantId"));
        assertEquals(1, result.get("rowCount"));
        verify(queryService).query(anyString(), anyString(), anyString(), anyString(), anyString(), anyMap(), anyInt());

        assertThrows(IllegalArgumentException.class,
                () -> service.queryReport("SELECT tenant_id FROM dwd.t WHERE tenant_id = 't1' LIMIT 5", Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> service.queryReport("SELECT * FROM themetis_md.md_material WHERE tenant_id = 't1' LIMIT 5", Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> service.queryReport("SELECT tenant_id FROM project_planning_summary_data "
                        + "WHERE tenant_id = 't1' LIMIT 5", Map.of()));
    }

    @Test
    void workbenchQueryAllowsWorkbenchSchemaButKeepsTenantAndBatchChecks() {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("schema", "themetis_data");
        detail.put("name", "pe_material_pegging");
        detail.put("columns", List.of(
                Map.of("name", "pegging_id"),
                Map.of("name", "tenant_id"),
                Map.of("name", "run_batch_id"),
                Map.of("name", "pegging_quantity")
        ));
        when(schemas.table(2L, "themetis_data", "pe_material_pegging")).thenReturn(detail);
        when(queryService.query(anyString(), anyString(), anyString(), anyString(), anyString(), anyMap(), anyInt()))
                .thenReturn(new QueryResult(
                        List.of("pegging_id", "tenant_id", "pegging_quantity"),
                        List.of(Map.of("pegging_id", 1, "tenant_id", "t1", "pegging_quantity", 9)),
                        false
                ));

        String sql = "SELECT pegging_id, pegging_quantity FROM themetis_data.pe_material_pegging "
                + "WHERE tenant_id = 't1' AND run_batch_id = '202612210000070' LIMIT 10";
        Map<String, Object> result = service.queryWorkbench(sql, Map.of());

        assertEquals("workbench_query", result.get("kind"));
        assertEquals(true, result.get("matched"));
        assertEquals(false, result.get("certified"));
        assertEquals(1, result.get("rowCount"));
        assertEquals("t1", result.get("tenantId"));

        // 必须带当前租户过滤
        assertThrows(IllegalArgumentException.class,
                () -> service.queryWorkbench("SELECT pegging_id FROM themetis_data.pe_material_pegging "
                        + "WHERE run_batch_id = '202612210000070' LIMIT 10", Map.of()));
        // pe_material_pegging 必须带 run_batch_id
        assertThrows(IllegalArgumentException.class,
                () -> service.queryWorkbench("SELECT pegging_id FROM themetis_data.pe_material_pegging "
                        + "WHERE tenant_id = 't1' LIMIT 10", Map.of()));
        // 非 APS 工作台 schema / 应用内部表 / 未写全 schema 都拒绝
        assertThrows(IllegalArgumentException.class,
                () -> service.queryWorkbench("SELECT tenant_id FROM dwd.t WHERE tenant_id = 't1' LIMIT 5", Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> service.queryWorkbench(
                        "SELECT * FROM themetis_report.rs_user WHERE tenant_id = 't1' LIMIT 5", Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> service.queryWorkbench("SELECT * FROM pe_material_pegging LIMIT 5", Map.of()));

        Map<String, Object> runBatch = new LinkedHashMap<>();
        runBatch.put("schema", "themetis_data");
        runBatch.put("name", "pe_run_batch");
        runBatch.put("columns", List.of(
                Map.of("name", "tenant_id"), Map.of("name", "run_batch_id"), Map.of("name", "instance_id")));
        when(schemas.table(2L, "themetis_data", "pe_run_batch")).thenReturn(runBatch);
        assertThrows(IllegalArgumentException.class,
                () -> service.queryWorkbench(
                        "SELECT run_batch_id FROM themetis_data.pe_run_batch LIMIT 5", Map.of()));
        Map<String, Object> batches = service.queryWorkbench(
                "SELECT run_batch_id FROM themetis_data.pe_run_batch WHERE tenant_id = 't1' LIMIT 5", Map.of());
        assertEquals("workbench_query", batches.get("kind"));
    }

    private static Map<String, Object> catalog() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("defaultDatasourceId", 2);
        metadata.put("defaultTenant", "t1");
        metadata.put("blockedTables", List.of());
        metadata.put("piiColumns", List.of());
        Map<String, Object> catalog = new LinkedHashMap<>();
        catalog.put("semanticVersion", "3.0.7");
        catalog.put("defaultDatasourceId", 2);
        catalog.put("defaultTenant", "t1");
        catalog.put("metadata", metadata);
        return catalog;
    }
}
