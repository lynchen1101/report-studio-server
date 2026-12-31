package com.reportstudio.ask;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AskPreviewStoreTest {
    @Test
    void consumesMatchingPreviewOnlyOnce() {
        long[] now = {1000L};
        AskPreviewStore store = new AskPreviewStore(1000L, () -> now[0]);
        String id = store.create("select 1", "3.0.7", 2L, "100008");

        assertFalse(store.consume(id, "select 2", "3.0.7", 2L, "100008"));
        assertFalse(store.consume(id, "select 1", "3.0.8", 2L, "100008"));
        assertFalse(store.consume(id, "select 1", "3.0.7", 3L, "100008"));
        assertFalse(store.consume(id, "select 1", "3.0.7", 2L, "999"));
        assertTrue(store.consume(id, "select 1", "3.0.7", 2L, "100008"));
        assertFalse(store.consume(id, "select 1", "3.0.7", 2L, "100008"));
    }

    @Test
    void expiresPreview() {
        long[] now = {1000L};
        AskPreviewStore store = new AskPreviewStore(100L, () -> now[0]);
        String id = store.create("select 1", "3.0.7", 2L, "100008");
        now[0] = 1101L;
        assertFalse(store.consume(id, "select 1", "3.0.7", 2L, "100008"));
    }
}
