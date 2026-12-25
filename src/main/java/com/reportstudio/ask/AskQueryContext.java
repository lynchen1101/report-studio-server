package com.reportstudio.ask;

public final class AskQueryContext {
    private static final ThreadLocal<Long> DATASOURCE = new ThreadLocal<>();
    private static final ThreadLocal<String> TENANT = new ThreadLocal<>();
    private static final ThreadLocal<String> SEMANTIC_VERSION = new ThreadLocal<>();

    private AskQueryContext() {
    }

    public static void apply(Long datasourceId, String tenantId) {
        apply(datasourceId, tenantId, null);
    }

    public static void apply(Long datasourceId, String tenantId, String semanticVersion) {
        if (datasourceId != null && datasourceId > 0) {
            DATASOURCE.set(datasourceId);
        }
        if (tenantId != null && !tenantId.isBlank()) {
            TENANT.set(tenantId.trim());
        }
        if (semanticVersion != null && !semanticVersion.isBlank()) {
            SEMANTIC_VERSION.set(semanticVersion.trim());
        }
    }

    public static void clear() {
        DATASOURCE.remove();
        TENANT.remove();
        SEMANTIC_VERSION.remove();
    }

    public static long datasource(long fallback) {
        Long value = DATASOURCE.get();
        return value == null || value <= 0 ? fallback : value;
    }

    public static String tenant(String fallback) {
        String value = TENANT.get();
        return value == null || value.isBlank() ? fallback : value;
    }

    public static String version(String fallback) {
        String value = SEMANTIC_VERSION.get();
        return value == null || value.isBlank() ? fallback : value;
    }
}
