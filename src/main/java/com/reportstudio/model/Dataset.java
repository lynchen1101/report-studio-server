package com.reportstudio.model;

import java.util.List;

public record Dataset(long id, String name, long datasourceId, String datasourceName, String sql, String kind,
                      List<String> params) {
    public Dataset(long id, String name, long datasourceId, String datasourceName, String sql) {
        this(id, name, datasourceId, datasourceName, sql, "sql", List.of());
    }

    public Dataset(long id, String name, long datasourceId, String datasourceName, String sql, String kind) {
        this(id, name, datasourceId, datasourceName, sql, kind, List.of());
    }
}
