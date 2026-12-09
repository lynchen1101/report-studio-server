package com.reportstudio.query;

public final class JdbcDrivers {
    private JdbcDrivers() {
    }

    public static String requireUrl(String jdbcUrl) {
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            throw new IllegalArgumentException("JDBC 地址不能为空");
        }
        String url = jdbcUrl.trim();
        if (driverOf(url) == null) {
            throw new IllegalArgumentException("只支持 MySQL、PostgreSQL、SQL Server、Oracle 数据源");
        }
        return url;
    }

    public static String resolve(String jdbcUrl, String driverClass) {
        String inferred = driverOf(jdbcUrl == null ? "" : jdbcUrl.trim());
        if (inferred != null) {
            return inferred;
        }
        if (driverClass != null && !driverClass.isBlank()) {
            return driverClass.trim();
        }
        throw new IllegalArgumentException("驱动类不能为空");
    }

    public static String driverOf(String url) {
        if (url.startsWith("jdbc:mysql:")) {
            return "com.mysql.cj.jdbc.Driver";
        }
        if (url.startsWith("jdbc:postgresql:")) {
            return "org.postgresql.Driver";
        }
        if (url.startsWith("jdbc:sqlserver:")) {
            return "com.microsoft.sqlserver.jdbc.SQLServerDriver";
        }
        if (url.startsWith("jdbc:oracle:")) {
            return "oracle.jdbc.OracleDriver";
        }
        return null;
    }
}
