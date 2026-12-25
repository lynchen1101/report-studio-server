package com.reportstudio.ask;

import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * Stores short-lived exploration SQL previews. Confirmation must present the
 * same SQL, semantic version, datasource and tenant that were previewed.
 */
@Component
public class AskPreviewStore {
    private static final int MAX_ENTRIES = 2000;
    private static final long DEFAULT_TTL_MS = 10 * 60_000L;

    private final long ttlMillis;
    private final LongSupplier clock;
    private final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>();

    public AskPreviewStore() {
        this(DEFAULT_TTL_MS, System::currentTimeMillis);
    }

    AskPreviewStore(long ttlMillis, LongSupplier clock) {
        this.ttlMillis = ttlMillis;
        this.clock = clock;
    }

    public synchronized String create(String sql, String version, long datasourceId, String tenantId) {
        purgeExpired();
        while (entries.size() >= MAX_ENTRIES) {
            entries.remove(entries.keySet().iterator().next());
        }
        String id = UUID.randomUUID().toString().replace("-", "");
        entries.put(id, new Entry(
                sql == null ? "" : sql,
                version == null ? "" : version,
                datasourceId,
                tenantId == null ? "" : tenantId,
                clock.getAsLong() + ttlMillis
        ));
        return id;
    }

    public synchronized boolean consume(String id, String sql, String version, long datasourceId, String tenantId) {
        if (id == null || id.isBlank()) {
            return false;
        }
        Entry entry = entries.get(id);
        if (entry == null) {
            return false;
        }
        if (entry.expiresAt <= clock.getAsLong()) {
            entries.remove(id);
            return false;
        }
        boolean matches = entry.sql.equals(sql == null ? "" : sql)
                && entry.version.equals(version == null ? "" : version)
                && entry.datasourceId == datasourceId
                && entry.tenantId.equals(tenantId == null ? "" : tenantId);
        if (matches) {
            entries.remove(id);
        }
        return matches;
    }

    private void purgeExpired() {
        long now = clock.getAsLong();
        entries.entrySet().removeIf(item -> item.getValue().expiresAt <= now);
    }

    private record Entry(String sql, String version, long datasourceId, String tenantId, long expiresAt) {
    }
}
