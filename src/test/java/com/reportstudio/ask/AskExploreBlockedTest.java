package com.reportstudio.ask;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.reportstudio.crypto.PasswordCipher;
import com.reportstudio.observability.AskMetrics;
import com.reportstudio.query.QueryService;
import com.reportstudio.query.SchemaCatalogService;
import com.reportstudio.repo.DatasourceRepository;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AskExploreBlockedTest {
    @Test
    void blockedTableMatchesSchemaExactlyInsteadOfByBareName() {
        Set<String> blocked = Set.of("themetis_bak.pe_material_pegging", "themetis_bak.pe_resource_pegging");

        assertTrue(AskExploreService.isBlocked(
                blocked, "themetis_bak", "pe_material_pegging"));
        assertFalse(AskExploreService.isBlocked(
                blocked, "themetis_data", "pe_material_pegging"));
        // 未带 schema 的 SQL 无法确定落点，仍保守拦截。
        assertTrue(AskExploreService.isBlocked(blocked, "", "pe_material_pegging"));
        assertTrue(AskExploreService.isBlocked(Set.of("legacy_table"), "any_schema", "legacy_table"));
    }

    @Test
    void metadataCatalogShowsUnblockedTableCountForCurrentDatasourceAndSchema() {
        SemanticAdminService semantic = mock(SemanticAdminService.class);
        SchemaCatalogService schemas = mock(SchemaCatalogService.class);
        AskExploreService explore = new AskExploreService(
                semantic,
                schemas,
                mock(QueryService.class),
                mock(DatasourceRepository.class),
                mock(PasswordCipher.class),
                mock(LlmClient.class),
                new ObjectMapper(),
                mock(AskRetrieveService.class),
                mock(AskPreviewStore.class),
                new AskMetrics());
        Map<String, Object> schemaRow = new LinkedHashMap<>();
        schemaRow.put("name", "s1");
        schemaRow.put("tableCount", 3);
        Map<String, Object> catalog = new LinkedHashMap<>();
        catalog.put("schemas", List.of(schemaRow));
        when(schemas.catalog(2L)).thenReturn(catalog);
        when(schemas.tables(2L, "s1", "")).thenReturn(Map.of("tables", List.of(
                Map.of("name", "allowed_table"),
                Map.of("name", "blocked_table"),
                Map.of("name", "other_schema_name"))));
        Map<String, Object> published = new LinkedHashMap<>();
        published.put("metadata", Map.of("blockedTables", List.of(
                Map.of("datasourceId", 2, "schema", "s1", "name", "blocked_table"),
                Map.of("datasourceId", 1, "schema", "s1", "name", "other_schema_name"))));
        when(semantic.publishedCatalog(null)).thenReturn(published);

        Map<String, Object> result = explore.metadataCatalog(2L);

        @SuppressWarnings("unchecked")
        Map<String, Object> row = ((List<Map<String, Object>>) result.get("schemas")).get(0);
        assertEquals(2, row.get("tableCount"));
        assertEquals(3, row.get("totalTableCount"));
        assertEquals(1, row.get("blockedTableCount"));
    }
}
