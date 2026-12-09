package com.reportstudio.repo;

import org.springframework.jdbc.support.KeyHolder;

import java.util.Map;

public final class JdbcKeys {
    private JdbcKeys() {
    }

    public static long id(KeyHolder keys) {
        if (keys.getKeyList() == null || keys.getKeyList().isEmpty()) {
            throw new IllegalStateException("保存失败");
        }
        Map<String, Object> row = keys.getKeyList().get(0);
        Object id = row.get("id");
        if (!(id instanceof Number)) {
            id = row.get("GENERATED_KEY");
        }
        if (!(id instanceof Number) && row.size() == 1) {
            id = row.values().iterator().next();
        }
        if (id instanceof Number number) {
            return number.longValue();
        }
        throw new IllegalStateException("保存失败");
    }
}
