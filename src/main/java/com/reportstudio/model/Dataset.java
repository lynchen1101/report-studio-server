package com.reportstudio.model;

public record Dataset(long id, String name, long datasourceId, String datasourceName, String sql, String kind) {
    public Dataset(long id, String name, long datasourceId, String datasourceName, String sql) {
        this(id, name, datasourceId, datasourceName, sql, "sql");
    }
}
