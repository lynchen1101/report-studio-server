package com.reportstudio.ask;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.reportstudio.query.SchemaCatalogService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AskRetrieveServiceRefreshTest {
    @SuppressWarnings("unchecked")
    @Test
    void expiredIndexReturnsImmediatelyAndRefreshesInBackground() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AskRetrieveService service = new AskRetrieveService(
                jdbc, mock(SchemaCatalogService.class), mock(SemanticAdminService.class), new ObjectMapper());
        AskRetrieveService.RetrieveDoc doc = new AskRetrieveService.RetrieveDoc(
                "table", "themetis_data.pe_material_pegging",
                "themetis_data.pe_material_pegging", "物料供需匹配",
                Map.of("schema", "themetis_data", "name", "pe_material_pegging"));
        Class<?> cachedType = Class.forName("com.reportstudio.ask.AskRetrieveService$CachedIndex");
        Constructor<?> ctor = cachedType.getDeclaredConstructor(List.class, long.class);
        ctor.setAccessible(true);
        Field cacheField = AskRetrieveService.class.getDeclaredField("cache");
        cacheField.setAccessible(true);
        ((Map<Long, Object>) cacheField.get(service)).put(2L, ctor.newInstance(List.of(doc), 0L));

        when(jdbc.queryForObject(anyString(), eq(Integer.class), any(Object[].class))).thenReturn(1);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(0);

        long started = System.currentTimeMillis();
        service.ensureIndex(2L, Set.of());
        long elapsed = System.currentTimeMillis() - started;

        assertTrue(elapsed < 1000, "stale index must not block request thread, elapsed=" + elapsed);
        verify(jdbc, timeout(3000).atLeastOnce()).update(anyString(), any(Object[].class));
    }

    @SuppressWarnings("unchecked")
    @Test
    void indexSchemaSkipsBlockedTablesAndTheirFields() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        SchemaCatalogService schemas = mock(SchemaCatalogService.class);
        AskRetrieveService service = new AskRetrieveService(
                jdbc, schemas, mock(SemanticAdminService.class), new ObjectMapper());
        when(schemas.catalog(2L)).thenReturn(Map.of(
                "schemas", List.of(Map.of("name", "themetis_data"))));
        when(schemas.tables(2L, "themetis_data", "")).thenReturn(Map.of(
                "tables", List.of(
                        Map.of("name", "safe_table", "type", "TABLE", "comment", "safe"),
                        Map.of("name", "blocked_table", "type", "TABLE", "comment", "blocked"))));
        when(schemas.listColumns(2L)).thenReturn(List.of(
                column("safe_table", "id", "safe id"),
                column("blocked_table", "secret_col", "secret column"),
                column("safe_table", "name", "name")));
        when(jdbc.batchUpdate(anyString(), anyList())).thenAnswer(invocation -> {
            List<?> rows = invocation.getArgument(1);
            return new int[rows.size()];
        });
        Method indexSchema = AskRetrieveService.class.getDeclaredMethod(
                "indexSchema", long.class, Set.class);
        indexSchema.setAccessible(true);

        indexSchema.invoke(service, 2L, Set.of("themetis_data.blocked_table", "blocked_table"));

        ArgumentCaptor<List<Object[]>> captor = ArgumentCaptor.forClass(List.class);
        verify(jdbc, atLeastOnce()).batchUpdate(anyString(), captor.capture());
        List<Object[]> rows = new ArrayList<>();
        captor.getAllValues().forEach(rows::addAll);
        assertTrue(rows.stream().anyMatch(row -> "themetis_data.safe_table".equals(row[3])));
        assertTrue(rows.stream().anyMatch(row -> "themetis_data.safe_table.id".equals(row[3])));
        assertFalse(rows.stream().anyMatch(row -> String.valueOf(row[3]).contains("blocked_table")));
    }

    private static Map<String, Object> column(String table, String name, String comment) {
        return Map.of(
                "schema", "themetis_data",
                "table", table,
                "column", name,
                "comment", comment,
                "tableComment", "table comment",
                "type", "text");
    }
}
