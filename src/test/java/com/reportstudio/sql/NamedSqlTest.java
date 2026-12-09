package com.reportstudio.sql;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class NamedSqlTest {

    @Test
    void replacesNamesAndKeepsLiterals() {
        NamedSql.Prepared prepared = NamedSql.prepare(
                "SELECT ':keep' AS label, name FROM demo WHERE age >= :minAge AND note = 'it''s :not' AND flag = :ok");
        assertEquals("SELECT ':keep' AS label, name FROM demo WHERE age >= ? AND note = 'it''s :not' AND flag = ?", prepared.sql());
        assertEquals(java.util.List.of("minAge", "ok"), prepared.names());
    }
}
