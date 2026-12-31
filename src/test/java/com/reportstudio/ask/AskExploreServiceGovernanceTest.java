package com.reportstudio.ask;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.reportstudio.crypto.PasswordCipher;
import com.reportstudio.observability.AskMetrics;
import com.reportstudio.query.QueryService;
import com.reportstudio.query.SchemaCatalogService;
import com.reportstudio.repo.DatasourceRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AskExploreServiceGovernanceTest {
    @AfterEach
    void clearContext() {
        AskQueryContext.clear();
    }

    @Test
    void usesPublishedBlockedTablesOnly() {
        SemanticAdminService semantic = mock(SemanticAdminService.class);
        when(semantic.publishedCatalog(null)).thenReturn(catalog(
                "3.0.7",
                "100008",
                List.of(Map.of("schema", "dwd", "name", "secret_table")),
                List.of("id_card")
        ));
        Map<String, Object> draftState = new LinkedHashMap<>();
        draftState.put("draft", Map.of("blockedTables", List.of()));
        when(semantic.metadata()).thenReturn(draftState);
        SchemaCatalogService schemas = mock(SchemaCatalogService.class);
        when(schemas.catalog(anyLong())).thenReturn(new LinkedHashMap<>());

        Map<String, Object> catalog = service(semantic, schemas).catalog();

        assertEquals("3.0.7", catalog.get("semanticVersion"));
        assertEquals("100008", catalog.get("tenantId"));
        assertTrue(((java.util.Collection<?>) catalog.get("blockedTables")).contains("dwd.secret_table"));
        verify(semantic, never()).metadata();
    }

    @Test
    void usesMetadataFromRequestedSemanticVersion() {
        SemanticAdminService semantic = mock(SemanticAdminService.class);
        when(semantic.publishedCatalog("2.0.0")).thenReturn(catalog(
                "2.0.0",
                "tenant-old",
                List.of(Map.of("schema", "dwd", "name", "old_blocked")),
                List.of()
        ));
        SchemaCatalogService schemas = mock(SchemaCatalogService.class);
        when(schemas.catalog(anyLong())).thenReturn(new LinkedHashMap<>());
        AskQueryContext.apply(null, null, "2.0.0");

        Map<String, Object> catalog = service(semantic, schemas).catalog();

        assertEquals("2.0.0", catalog.get("semanticVersion"));
        assertEquals("tenant-old", catalog.get("tenantId"));
        assertTrue(((java.util.Collection<?>) catalog.get("blockedTables")).contains("dwd.old_blocked"));
        verify(semantic).publishedCatalog("2.0.0");
        verify(semantic, never()).publishedCatalog(null);
    }

    private static AskExploreService service(SemanticAdminService semantic, SchemaCatalogService schemas) {
        return new AskExploreService(
                semantic,
                schemas,
                mock(QueryService.class),
                mock(DatasourceRepository.class),
                mock(PasswordCipher.class),
                mock(LlmClient.class),
                new ObjectMapper(),
                mock(AskRetrieveService.class),
                new AskPreviewStore(),
                mock(AskMetrics.class)
        );
    }

    private static Map<String, Object> catalog(String version,
                                               String tenant,
                                               List<Map<String, Object>> blocked,
                                               List<String> pii) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("defaultDatasourceId", 2);
        metadata.put("defaultTenant", tenant);
        metadata.put("blockedTables", blocked);
        metadata.put("piiColumns", pii);
        Map<String, Object> catalog = new LinkedHashMap<>();
        catalog.put("semanticVersion", version);
        catalog.put("defaultTenant", tenant);
        catalog.put("defaultDatasourceId", 2);
        catalog.put("metadata", metadata);
        return catalog;
    }
}
