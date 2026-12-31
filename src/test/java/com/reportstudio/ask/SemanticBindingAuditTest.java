package com.reportstudio.ask;

import com.reportstudio.query.SchemaCatalogService;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SemanticBindingAuditTest {
    @Test
    @SuppressWarnings("unchecked")
    void reportsUnboundTermsAliasDriftAndUnusedMetadataFields() {
        SemanticAdminService semantic = mock(SemanticAdminService.class);
        SchemaCatalogService schemas = mock(SchemaCatalogService.class);
        when(semantic.publishedCatalog("v1")).thenReturn(catalog());
        when(semantic.metadata()).thenReturn(Map.of("publishedVersion", "v1", "dirty", true));

        Map<String, Object> out = new SemanticBindingAuditService(semantic, schemas)
                .audit("v1", false);
        Map<String, Object> summary = (Map<String, Object>) out.get("summary");

        assertEquals(1, summary.get("metricCount"));
        assertEquals(1, summary.get("unboundGlossaryTermCount"));
        assertEquals(1, summary.get("glossaryMetricAliasExtraCount"));
        assertEquals(1, summary.get("metricWithoutCompileSqlCount"));
        assertEquals(false, summary.get("schemaChecked"));
        assertEquals(true, out.get("draftDirty"));

        Set<String> codes = codes((List<Map<String, Object>>) out.get("findings"));
        assertTrue(codes.containsAll(Set.of(
                "GLOSSARY_TERMS_UNBOUND",
                "GLOSSARY_ALIAS_NOT_IN_METRIC_DEFINITION",
                "METADATA_TABLE_FIELDS_PARTIAL"
        )));
        verifyNoInteractions(schemas);
    }

    @Test
    @SuppressWarnings("unchecked")
    void reportsMissingPhysicalTableAndMissingGovernanceColumn() {
        SemanticAdminService semantic = mock(SemanticAdminService.class);
        SchemaCatalogService schemas = mock(SchemaCatalogService.class);
        when(semantic.publishedCatalog(null)).thenReturn(catalog());
        when(semantic.metadata()).thenReturn(Map.of("publishedVersion", "v1", "dirty", false));
        when(schemas.table(2L, "themetis_data", "demo"))
                .thenReturn(Map.of("columns", List.of(Map.of("name", "tenant_id"))));

        Map<String, Object> out = new SemanticBindingAuditService(semantic, schemas)
                .audit(null, true);
        Map<String, Object> summary = (Map<String, Object>) out.get("summary");
        Set<String> codes = codes((List<Map<String, Object>>) out.get("findings"));

        assertEquals(true, summary.get("schemaChecked"));
        assertTrue(codes.contains("METADATA_TABLE_COLUMN_MISSING"));
        assertFalse(codes.contains("METADATA_TABLE_NOT_FOUND"));

        when(semantic.publishedCatalog("v1")).thenReturn(catalog());
        when(schemas.table(2L, "themetis_data", "demo"))
                .thenThrow(new NoSuchElementException("表不存在"));
        Map<String, Object> missing = new SemanticBindingAuditService(semantic, schemas)
                .audit("v1", true);
        Map<String, Object> missingSummary = (Map<String, Object>) missing.get("summary");
        assertEquals(1, missingSummary.get("missingPhysicalTableCount"));
        assertTrue(codes((List<Map<String, Object>>) missing.get("findings")).contains("METADATA_TABLE_NOT_FOUND"));
    }

    private static Set<String> codes(List<Map<String, Object>> findings) {
        Set<String> out = new LinkedHashSet<>();
        for (Map<String, Object> finding : findings) {
            out.add(String.valueOf(finding.get("code")));
        }
        return out;
    }

    private static Map<String, Object> catalog() {
        Map<String, Object> catalog = new LinkedHashMap<>();
        catalog.put("semanticVersion", "v1");
        catalog.put("defaultDatasourceId", 2);
        catalog.put("metrics", List.of(metric()));
        catalog.put("glossary", glossary());
        catalog.put("metadata", metadata());
        return catalog;
    }

    private static Map<String, Object> metric() {
        Map<String, Object> metric = new LinkedHashMap<>();
        metric.put("id", "demo");
        metric.put("title", "演示指标");
        metric.put("schema", "themetis_data");
        metric.put("table", "demo");
        metric.put("aliases", List.of("演示"));
        metric.put("sampleQuestions", List.of("演示指标是多少？"));
        metric.put("periodKind", "date-range");
        return metric;
    }

    private static Map<String, Object> glossary() {
        Map<String, Object> glossary = new LinkedHashMap<>();
        glossary.put("terms", List.of(Map.of("term", "示例术语", "definition", "尚未绑定的术语")));
        Map<String, Object> aliases = new LinkedHashMap<>();
        aliases.put("metrics", Map.of("demo", List.of("演示", "业务别名")));
        aliases.put("dimensions", Map.of("organization_code", List.of("组织")));
        glossary.put("aliases", aliases);
        glossary.put("time", List.of(Map.of("id", "current_period", "phrases", List.of("本期"),
                "resolve", "latest_complete_period")));
        return glossary;
    }

    private static Map<String, Object> metadata() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("defaultTenant", "100008");
        metadata.put("defaultDatasourceId", 2);
        metadata.put("blockedTables", List.of(Map.of("schema", "themetis_data", "name", "blocked")));
        metadata.put("piiColumns", List.of("planner_name"));
        List<Map<String, Object>> tables = new ArrayList<>();
        Map<String, Object> table = new LinkedHashMap<>();
        table.put("schema", "themetis_data");
        table.put("name", "demo");
        table.put("tenantColumn", "tenant_id");
        table.put("periodColumn", "period_code");
        table.put("snapshotColumn", "");
        table.put("periodKind", "date-range");
        table.put("sensitiveColumns", List.of());
        tables.add(table);
        metadata.put("tables", tables);
        return metadata;
    }
}
