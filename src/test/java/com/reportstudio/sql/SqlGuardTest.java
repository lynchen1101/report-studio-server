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

    @Test
    void askGuardRejectsDangerousFunctionsAndSystemTables() {
        assertThrows(IllegalArgumentException.class,
                () -> SqlGuard.validateForAsk("SELECT pg_sleep(10)"));
        assertThrows(IllegalArgumentException.class,
                () -> SqlGuard.validateForAsk("SELECT pg_catalog.pg_read_file('/etc/passwd')"));
        assertThrows(IllegalArgumentException.class,
                () -> SqlGuard.validateForAsk("SELECT * FROM pg_catalog.pg_class"));
        assertThrows(IllegalArgumentException.class,
                () -> SqlGuard.validateForAsk("SELECT * FROM information_schema.tables"));
        assertThrows(IllegalArgumentException.class,
                () -> SqlGuard.validateForAsk("SELECT * FROM pg_class"));
    }

    @Test
    void askGuardAllowsNormalBusinessSelect() {
        String sql = "SELECT tenant_id, SUM(amount) FROM dwd.sales WHERE tenant_id = '100008' GROUP BY tenant_id";
        assertEquals(sql, SqlGuard.validateForAsk(sql));
        assertEquals(
                "SELECT 'pg_sleep(' AS note FROM dwd.sales",
                SqlGuard.validateForAsk("SELECT 'pg_sleep(' AS note FROM dwd.sales")
        );
    }
}
