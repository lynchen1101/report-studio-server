package com.reportstudio.model;

public record DatasourceView(long id, String name, String jdbcUrl, String username, String driverClass) {
    public static DatasourceView from(Datasource source) {
        return new DatasourceView(source.id(), source.name(), source.jdbcUrl(), source.username(), source.driverClass());
    }
}
