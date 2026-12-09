package com.reportstudio.model;

public record Datasource(long id, String name, String jdbcUrl, String username, String passwordEnc, String driverClass) {
}
