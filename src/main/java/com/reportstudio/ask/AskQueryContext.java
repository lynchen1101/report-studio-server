package com.reportstudio.ask;

public final class AskQueryContext {
    private static final ThreadLocal<Long> DATASOURCE = new ThreadLocal<>();
    private static final ThreadLocal<String> TENANT = new ThreadLocal<>();

    private AskQueryContext() {
    }

    public static void apply(Long datasourceId, String tenantId) {
        if (datasourceId != null && datasourceId > 0) {
            DATASOURCE.set(datasourceId);
        }
        if (tenantId != null && !tenantId.isBlank()) {
            TENANT.set(tenantId.trim());
        }
    }

    public static void clear() {
        DATASOURCE.remove();
        TENANT.remove();
    }

    public static long datasource(long fallback) {
        Long value = DATASOURCE.get();
        return value == null || value <= 0 ? fallback : value;
    }

    public static String tenant(String fallback) {
        String value = TENANT.get();
        return value == null || value.isBlank() ? fallback : value;
    }
}
