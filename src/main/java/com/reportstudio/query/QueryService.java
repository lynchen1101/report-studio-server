package com.reportstudio.query;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.reportstudio.sql.NamedSql;
import com.reportstudio.sql.SqlGuard;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

@Service
public class QueryService {
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String PG_OBJECT = "org.postgresql.util.PGobject";
    private final int maxRows;
    private final ObjectMapper mapper;
    private final DataSource dataSource;

    public QueryService(@Value("${report-studio.max-rows:2000}") int maxRows,
                        ObjectMapper mapper,
                        DataSource dataSource) {
        this.maxRows = maxRows;
        this.mapper = mapper;
        this.dataSource = dataSource;
    }

    public void testConnection(String jdbcUrl, String username, String password, String driverClass) {
        String url = JdbcDrivers.requireUrl(jdbcUrl);
        String driver = JdbcDrivers.resolve(url, driverClass);
        try {
            Class.forName(driver);
            try (Connection connection = open(url, username, password)) {
                if (!connection.isValid(3)) {
                    throw new IllegalArgumentException("连接失败");
                }
            }
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalArgumentException("连接失败：" + ex.getMessage());
        }
    }

    public QueryResult query(String jdbcUrl, String username, String password, String driverClass, String sql) {
        return query(jdbcUrl, username, password, driverClass, sql, Map.of());
    }

    public QueryResult query(String jdbcUrl, String username, String password, String driverClass, String sql,
                             Map<String, String> params) {
        return query(jdbcUrl, username, password, driverClass, sql, params, maxRows);
    }

    public QueryResult query(String jdbcUrl, String username, String password, String driverClass, String sql,
                             Map<String, String> params, int rowLimit) {
        String checked = SqlGuard.validate(sql);
        NamedSql.Prepared prepared = NamedSql.prepare(checked);
        String url = JdbcDrivers.requireUrl(jdbcUrl);
        String driver = JdbcDrivers.resolve(url, driverClass);
        try {
            Class.forName(driver);
        } catch (ClassNotFoundException ex) {
            throw new IllegalArgumentException("找不到驱动：" + driver);
        }
        try (Connection connection = open(url, username, password)) {
            return execute(connection, prepared, params, false, rowLimit);
        } catch (SQLException ex) {
            throw new IllegalArgumentException("查询失败：" + ex.getMessage());
        }
    }

    public QueryResult queryLocal(String sql, Map<String, String> params) {
        String checked = SqlGuard.validate(sql);
        NamedSql.Prepared prepared = NamedSql.prepare(checked);
        try (Connection connection = dataSource.getConnection()) {
            return execute(connection, prepared, params, true, maxRows);
        } catch (SQLException ex) {
            throw new IllegalArgumentException("查询失败：" + ex.getMessage());
        }
    }

    private QueryResult execute(Connection connection, NamedSql.Prepared prepared,
                                Map<String, String> params, boolean parseJson, int rowLimit) throws SQLException {
        int limit = rowLimit <= 0 ? maxRows : rowLimit;
        boolean originalAutoCommit = connection.getAutoCommit();
        boolean originalReadOnly = connection.isReadOnly();
        try {
            connection.setReadOnly(true);
            connection.setAutoCommit(false);
            beginReadOnly(connection);
            try (PreparedStatement statement = connection.prepareStatement(prepared.sql())) {
                statement.setMaxRows(limit + 1);
                statement.setQueryTimeout(30);
                bind(statement, prepared.names(), params);
                try (ResultSet rs = statement.executeQuery()) {
                    ResultSetMetaData meta = rs.getMetaData();
                    List<String> columns = columnNames(meta);
                    List<Map<String, Object>> rows = new ArrayList<>();
                    boolean truncated = false;
                    while (rs.next()) {
                        if (rows.size() >= limit) {
                            truncated = true;
                            break;
                        }
                        Map<String, Object> row = new LinkedHashMap<>();
                        for (int i = 1; i <= columns.size(); i++) {
                            row.put(columns.get(i - 1), readValue(rs, i, parseJson));
                        }
                        rows.add(row);
                    }
                    return new QueryResult(columns, rows, truncated);
                }
            }
        } finally {
            try {
                connection.rollback();
            } catch (SQLException ignored) {
                // Best-effort cleanup; connection is closed by the caller or returned to the pool.
            }
            try {
                connection.setReadOnly(originalReadOnly);
            } catch (SQLException ignored) {
                // Some drivers do not support restoring the read-only hint.
            }
            try {
                connection.setAutoCommit(originalAutoCommit);
            } catch (SQLException ignored) {
                // Best-effort cleanup for pooled connections.
            }
        }
    }

    static void beginReadOnly(Connection connection) throws SQLException {
        String product = connection.getMetaData().getDatabaseProductName();
        String name = product == null ? "" : product.toLowerCase(Locale.ROOT);
        try (Statement statement = connection.createStatement()) {
            if (name.contains("postgresql") || name.contains("oracle")) {
                statement.execute("SET TRANSACTION READ ONLY");
            } else if (name.contains("mysql") || name.contains("mariadb")) {
                statement.execute("START TRANSACTION READ ONLY");
            }
        }
    }

    private Connection open(String jdbcUrl, String username, String password) throws SQLException {
        Properties properties = new Properties();
        properties.setProperty("user", username == null ? "" : username);
        properties.setProperty("password", password == null ? "" : password);
        properties.setProperty("connectTimeout", "5000");
        properties.setProperty("socketTimeout", "30000");
        return DriverManager.getConnection(jdbcUrl, properties);
    }

    public List<String> tables(String jdbcUrl, String username, String password, String driverClass) {
        return metadata(jdbcUrl, username, password, driverClass, null);
    }

    public List<String> columns(String jdbcUrl, String username, String password, String driverClass, String table) {
        if (table == null || !table.matches("[A-Za-z_][A-Za-z0-9_]{0,63}")) {
            throw new IllegalArgumentException("表名无效");
        }
        return metadata(jdbcUrl, username, password, driverClass, table);
    }

    private List<String> metadata(String jdbcUrl, String username, String password, String driverClass, String table) {
        String url = JdbcDrivers.requireUrl(jdbcUrl);
        String driver = JdbcDrivers.resolve(url, driverClass);
        try {
            Class.forName(driver);
            try (Connection connection = open(url, username, password)) {
                DatabaseMetaData meta = connection.getMetaData();
                List<String> names = new ArrayList<>();
                if (table == null) {
                    try (ResultSet rs = meta.getTables(connection.getCatalog(), null, "%", new String[]{"TABLE", "VIEW"})) {
                        while (rs.next() && names.size() < 200) {
                            names.add(rs.getString("TABLE_NAME"));
                        }
                    }
                } else {
                    try (ResultSet rs = meta.getColumns(connection.getCatalog(), null, table, "%")) {
                        while (rs.next() && names.size() < 200) {
                            names.add(rs.getString("COLUMN_NAME"));
                        }
                    }
                }
                return names;
            }
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalArgumentException("读取表结构失败：" + ex.getMessage());
        }
    }

    private static void bind(PreparedStatement statement, List<String> names, Map<String, String> params) throws SQLException {
        for (int i = 0; i < names.size(); i++) {
            String value = params == null ? null : params.get(names.get(i));
            if (value == null || value.isBlank()) {
                statement.setObject(i + 1, null);
            } else {
                statement.setString(i + 1, value);
            }
        }
    }

    private static List<String> columnNames(ResultSetMetaData meta) throws SQLException {
        LinkedHashSet<String> used = new LinkedHashSet<>();
        List<String> columns = new ArrayList<>();
        for (int i = 1; i <= meta.getColumnCount(); i++) {
            String label = meta.getColumnLabel(i);
            if (label == null || label.isBlank()) {
                label = "col" + i;
            }
            String unique = label;
            int suffix = 2;
            while (!used.add(unique)) {
                unique = label + "_" + suffix++;
            }
            columns.add(unique);
        }
        return columns;
    }

    private Object readValue(ResultSet rs, int index, boolean parseJson) throws SQLException {
        Object value = rs.getObject(index);
        if (value == null || value instanceof byte[]) {
            return null;
        }
        if (PG_OBJECT.equals(value.getClass().getName())) {
            try {
                String type = (String) value.getClass().getMethod("getType").invoke(value);
                String raw = (String) value.getClass().getMethod("getValue").invoke(value);
                if (raw == null) {
                    return null;
                }
                if (parseJson && ("json".equalsIgnoreCase(type) || "jsonb".equalsIgnoreCase(type))) {
                    return mapper.readTree(raw);
                }
                return raw;
            } catch (Exception ex) {
                return value.toString();
            }
        }
        if (value instanceof JsonNode node) {
            return node;
        }
        if (value instanceof Timestamp timestamp) {
            return timestamp.toLocalDateTime().format(DATE_TIME);
        }
        if (value instanceof LocalDateTime dateTime) {
            return dateTime.format(DATE_TIME);
        }
        if (value instanceof LocalDate date) {
            return date.toString();
        }
        if (value instanceof java.sql.Date date) {
            return date.toLocalDate().toString();
        }
        if (value instanceof Time time) {
            return time.toLocalTime().toString();
        }
        if (value instanceof BigDecimal || value instanceof Number || value instanceof Boolean) {
            return value;
        }
        return value.toString();
    }
}
