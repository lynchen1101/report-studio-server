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
