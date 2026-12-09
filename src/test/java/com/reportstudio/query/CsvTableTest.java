package com.reportstudio.query;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CsvTableTest {
    @Test
    void readsHeaderAndQuotedComma() {
        QueryResult result = CsvTable.parse("name,note\n小红,\"a,b\"\n");
        assertEquals(java.util.List.of("name", "note"), result.columns());
        assertEquals("小红", result.rows().get(0).get("name"));
        assertEquals("a,b", result.rows().get(0).get("note"));
    }
}
