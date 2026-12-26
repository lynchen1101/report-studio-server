package com.reportstudio.ask;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SemanticAdminServiceCompactTest {
    @Test
    @SuppressWarnings("unchecked")
    void stripsBlockedTablesWithoutMutatingSourceCatalog() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("blockedTables", List.of(Map.of("schema", "themetis_data", "name", "in_bom_20260101")));
        metadata.put("tables", List.of(Map.of("schema", "themetis_data", "name", "in_bom")));
        Map<String, Object> catalog = new LinkedHashMap<>();
        catalog.put("semanticVersion", "3.0.10");
        catalog.put("metrics", List.of());
        catalog.put("metadata", metadata);

        Map<String, Object> compact = SemanticAdminService.compactCatalogForAgent(catalog);
        Map<String, Object> compactMetadata = (Map<String, Object>) compact.get("metadata");

        assertFalse(compactMetadata.containsKey("blockedTables"));
        assertEquals(metadata.get("tables"), compactMetadata.get("tables"));
        assertEquals("3.0.10", compact.get("semanticVersion"));
        assertTrue(metadata.containsKey("blockedTables"));
    }

    @Test
    void handlesCatalogWithoutMetadata() {
        Map<String, Object> catalog = new LinkedHashMap<>();
        catalog.put("semanticVersion", "3.0.10");
        Map<String, Object> compact = SemanticAdminService.compactCatalogForAgent(catalog);

        assertEquals("3.0.10", compact.get("semanticVersion"));
        assertFalse(compact.containsKey("metadata"));
    }
}
