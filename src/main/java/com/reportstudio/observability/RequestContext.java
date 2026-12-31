package com.reportstudio.observability;

import org.slf4j.MDC;

import java.util.UUID;
import java.util.regex.Pattern;

public final class RequestContext {
    private static final String MDC_KEY = "requestId";
    private static final Pattern VALID_ID = Pattern.compile("[A-Za-z0-9_.-]{1,128}");
    private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

    private RequestContext() {
    }

    public static String normalize(String incoming) {
        String value = incoming == null ? "" : incoming.trim();
        if (!value.isEmpty() && VALID_ID.matcher(value).matches()) {
            return value;
        }
        return UUID.randomUUID().toString().replace("-", "");
    }

    public static void set(String requestId) {
        if (requestId == null || requestId.isBlank()) {
            clear();
            return;
        }
        CURRENT.set(requestId);
        MDC.put(MDC_KEY, requestId);
    }

    public static String current() {
        String value = CURRENT.get();
        return value == null ? MDC.get(MDC_KEY) : value;
    }

    public static void clear() {
        CURRENT.remove();
        MDC.remove(MDC_KEY);
    }
}
