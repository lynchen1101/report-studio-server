package com.reportstudio.sql;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SqlGuardTest {

    @Test
    void acceptsSelectAndStripsSemicolon() {
        assertEquals("SELECT id FROM demo", SqlGuard.validate("  SELECT id FROM demo;  "));
    }

    @Test
    void acceptsWithQuery() {
        String sql = "WITH t AS (SELECT 1 AS id) SELECT id FROM t";
        assertEquals(sql, SqlGuard.validate(sql));
    }

    @Test
    void acceptsNamedParameterOutsideStrings() {
        String sql = "SELECT name FROM demo WHERE age >= :minAge AND note <> ':minAge'";
        assertEquals(sql, SqlGuard.validate(sql));
    }

    @Test
    void rejectsWriteAndMultipleStatements() {
        assertThrows(IllegalArgumentException.class, () -> SqlGuard.validate("UPDATE demo SET name = 'a'"));
        assertThrows(IllegalArgumentException.class, () -> SqlGuard.validate("DELETE FROM demo"));
        assertThrows(IllegalArgumentException.class, () -> SqlGuard.validate("SELECT 1; SELECT 2"));
        assertThrows(IllegalArgumentException.class, () -> SqlGuard.validate("SELECT * FROM demo FOR UPDATE"));
        assertThrows(IllegalArgumentException.class, () -> SqlGuard.validate("SELECT * INTO OUTFILE '/tmp/a.csv' FROM demo"));
    }
}
