package com.reportstudio.query;

import com.reportstudio.crypto.PasswordCipher;
import com.reportstudio.model.Datasource;
import com.reportstudio.repo.DatasourceRepository;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class SchemaCatalogService {
    private static final Pattern COMMENT_RELATION = Pattern.compile("(?:自身)?外键[:：]\\s*([A-Za-z0-9_$.]+)");
    private static final Set<String> PG_SYSTEM = Set.of("pg_catalog", "information_schema");
    private static final Set<String> MYSQL_SYSTEM = Set.of("mysql", "information_schema", "performance_schema", "sys");

    private final DatasourceRepository datasources;
    private final PasswordCipher cipher;

    public SchemaCatalogService(DatasourceRepository datasources, PasswordCipher cipher) {
        this.datasources = datasources;
        this.cipher = cipher;
    }

    public Map<String, Object> catalog(long datasourceId) {
        Datasource source = required(datasourceId);
        try (Connection connection = open(source)) {
            String dialect = dialect(source.jdbcUrl());
            List<Map<String, Object>> schemas = switch (dialect) {
                case "postgres" -> postgresSchemas(connection);
                case "mysql" -> mysqlSchemas(connection);
                default -> genericSchemas(connection);
            };
            Map<String, Object> out = datasourceInfo(source, dialect);
            out.put("schemas", schemas);
            return out;
        } catch (SQLException ex) {
            throw new IllegalArgumentException("读取数据库 schema 失败：" + ex.getMessage());
        }
    }

    public Map<String, Object> tables(long datasourceId, String schema, String query) {
        String schemaName = requireName(schema, "schema");
        Datasource source = required(datasourceId);
        try (Connection connection = open(source)) {
            String dialect = dialect(source.jdbcUrl());
            List<Map<String, Object>> tables = switch (dialect) {
                case "postgres" -> postgresTables(connection, schemaName, query);
                case "mysql" -> mysqlTables(connection, schemaName, query);
                default -> genericTables(connection, schemaName, query);
            };
            Map<String, Object> out = datasourceInfo(source, dialect);
            out.put("schema", schemaName);
            out.put("tables", tables);
            return out;
        } catch (SQLException ex) {
            throw new IllegalArgumentException("读取表清单失败：" + ex.getMessage());
        }
    }

    public Map<String, Object> table(long datasourceId, String schema, String table) {
        String schemaName = requireName(schema, "schema");
        String tableName = requireName(table, "表名");
        Datasource source = required(datasourceId);
        try (Connection connection = open(source)) {
            String dialect = dialect(source.jdbcUrl());
            Map<String, Object> detail = switch (dialect) {
                case "postgres" -> postgresTable(connection, schemaName, tableName);
                case "mysql" -> mysqlTable(connection, schemaName, tableName);
                default -> genericTable(connection, schemaName, tableName);
            };
            if (detail == null) {
                throw new NoSuchElementException("表不存在：" + schemaName + "." + tableName);
            }
            Map<String, Object> out = datasourceInfo(source, dialect);
            out.putAll(detail);
            return out;
        } catch (SQLException ex) {
            throw new IllegalArgumentException("读取表结构失败：" + ex.getMessage());
        }
    }

    public List<Map<String, Object>> searchColumns(long datasourceId, String query) {
        String keyword = query == null ? "" : query.trim();
        if (keyword.isBlank()) {
            return List.of();
        }
        Datasource source = required(datasourceId);
        try (Connection connection = open(source)) {
            String dialect = dialect(source.jdbcUrl());
            return switch (dialect) {
                case "postgres" -> postgresSearchColumns(connection, keyword);
                case "mysql" -> mysqlSearchColumns(connection, keyword);
                default -> genericSearchColumns(connection, keyword);
            };
        } catch (SQLException ex) {
            throw new IllegalArgumentException("读取字段失败：" + ex.getMessage());
        }
    }

    public List<Map<String, Object>> listColumns(long datasourceId) {
        Datasource source = required(datasourceId);
        try (Connection connection = open(source)) {
            String dialect = dialect(source.jdbcUrl());
            return switch (dialect) {
                case "postgres" -> postgresListColumns(connection);
                case "mysql" -> mysqlListColumns(connection);
                default -> genericListColumns(connection);
            };
        } catch (SQLException ex) {
            throw new IllegalArgumentException("读取字段清单失败：" + ex.getMessage());
        }
    }

    private List<Map<String, Object>> postgresSchemas(Connection connection) throws SQLException {
        String sql = """
                select n.nspname as name,
                       count(c.oid) filter (where c.relkind in ('r','p','v','m'))::int as table_count
                from pg_namespace n
                left join pg_class c on c.relnamespace = n.oid and c.relkind in ('r','p','v','m')
                where n.nspname not in ('pg_catalog', 'information_schema')
                  and n.nspname not like 'pg_toast%'
                  and n.nspname not like 'pg_temp%'
                group by n.nspname
                order by n.nspname
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet rs = statement.executeQuery()) {
            return schemaRows(rs);
        }
    }

    private List<Map<String, Object>> postgresTables(Connection connection, String schema, String query) throws SQLException {
        String sql = """
                select c.relname as name,
                       case c.relkind
                         when 'v' then 'VIEW'
                         when 'm' then 'MATERIALIZED VIEW'
                         when 'p' then 'PARTITIONED TABLE'
                         else 'TABLE'
                       end as type,
                       obj_description(c.oid, 'pg_class') as comment,
                       greatest(c.reltuples, 0)::bigint as estimated_rows
                from pg_class c
                join pg_namespace n on n.oid = c.relnamespace
                where n.nspname = ?
                  and c.relkind in ('r','p','v','m')
                  and (? = '' or c.relname ilike ? or coalesce(obj_description(c.oid, 'pg_class'), '') ilike ?)
                order by c.relname
                """;
        String keyword = query == null ? "" : query.trim();
        String like = "%" + keyword + "%";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, schema);
            statement.setString(2, keyword);
            statement.setString(3, like);
            statement.setString(4, like);
            try (ResultSet rs = statement.executeQuery()) {
                return tableRows(rs);
            }
        }
    }

    private Map<String, Object> postgresTable(Connection connection, String schema, String table) throws SQLException {
        Map<String, Object> header = postgresHeader(connection, schema, table);
        if (header == null) {
            return null;
        }
        List<Map<String, Object>> columns = postgresColumns(connection, schema, table);
        header.put("columns", columns);
        header.put("constraints", postgresConstraints(connection, schema, table));
        header.put("indexes", postgresIndexes(connection, schema, table));
        header.put("relations", postgresRelations(connection, schema, table));
        header.put("commentRelations", commentRelations(columns));
        return header;
    }

    private Map<String, Object> postgresHeader(Connection connection, String schema, String table) throws SQLException {
        String sql = """
                select c.relname as name,
                       case c.relkind
                         when 'v' then 'VIEW'
                         when 'm' then 'MATERIALIZED VIEW'
                         when 'p' then 'PARTITIONED TABLE'
                         else 'TABLE'
                       end as type,
                       obj_description(c.oid, 'pg_class') as comment,
                       greatest(c.reltuples, 0)::bigint as estimated_rows
                from pg_class c
                join pg_namespace n on n.oid = c.relnamespace
                where n.nspname = ? and c.relname = ? and c.relkind in ('r','p','v','m')
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, schema);
            statement.setString(2, table);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                Map<String, Object> header = new LinkedHashMap<>();
                header.put("schema", schema);
                header.put("name", rs.getString("name"));
                header.put("type", rs.getString("type"));
                header.put("comment", blankToNull(rs.getString("comment")));
                header.put("estimatedRows", rs.getLong("estimated_rows"));
                return header;
            }
        }
    }

    private List<Map<String, Object>> postgresColumns(Connection connection, String schema, String table) throws SQLException {
        String sql = """
                select a.attnum as ordinal,
                       a.attname as name,
                       format_type(a.atttypid, a.atttypmod) as type,
                       not a.attnotnull as nullable,
                       pg_get_expr(ad.adbin, ad.adrelid) as default_value,
                       col_description(a.attrelid, a.attnum) as comment,
                       exists (
                         select 1 from pg_constraint con
                         where con.conrelid = a.attrelid and con.contype = 'p' and a.attnum = any (con.conkey)
                       ) as primary_key
                from pg_attribute a
                join pg_class c on c.oid = a.attrelid
                join pg_namespace n on n.oid = c.relnamespace
                left join pg_attrdef ad on ad.adrelid = a.attrelid and ad.adnum = a.attnum
                where n.nspname = ? and c.relname = ? and a.attnum > 0 and not a.attisdropped
                order by a.attnum
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, schema);
            statement.setString(2, table);
            try (ResultSet rs = statement.executeQuery()) {
                List<Map<String, Object>> columns = new ArrayList<>();
                while (rs.next()) {
                    Map<String, Object> column = new LinkedHashMap<>();
                    column.put("ordinal", rs.getInt("ordinal"));
                    column.put("name", rs.getString("name"));
                    column.put("type", rs.getString("type"));
                    column.put("nullable", rs.getBoolean("nullable"));
                    column.put("defaultValue", blankToNull(rs.getString("default_value")));
                    column.put("comment", blankToNull(rs.getString("comment")));
                    column.put("primaryKey", rs.getBoolean("primary_key"));
                    columns.add(column);
                }
                return columns;
            }
        }
    }

    private List<Map<String, Object>> postgresConstraints(Connection connection, String schema, String table) throws SQLException {
        String sql = """
                select con.conname as name,
                       con.contype as type,
                       pg_get_constraintdef(con.oid) as definition,
                       coalesce((
                         select string_agg(a.attname, ',' order by cols.ord)
                         from unnest(con.conkey) with ordinality as cols(attnum, ord)
                         join pg_attribute a on a.attrelid = con.conrelid and a.attnum = cols.attnum
                       ), '') as columns
                from pg_constraint con
                join pg_class c on c.oid = con.conrelid
                join pg_namespace n on n.oid = c.relnamespace
                where n.nspname = ? and c.relname = ?
                order by con.contype, con.conname
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, schema);
            statement.setString(2, table);
            try (ResultSet rs = statement.executeQuery()) {
                List<Map<String, Object>> constraints = new ArrayList<>();
                while (rs.next()) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("name", rs.getString("name"));
                    item.put("type", constraintType(rs.getString("type")));
                    item.put("definition", rs.getString("definition"));
                    item.put("columns", splitCsv(rs.getString("columns")));
                    constraints.add(item);
                }
                return constraints;
            }
        }
    }

    private List<Map<String, Object>> postgresIndexes(Connection connection, String schema, String table) throws SQLException {
        String sql = """
                select i.relname as name,
                       ix.indisunique as unique_index,
                       ix.indisprimary as primary_index,
                       pg_get_indexdef(ix.indexrelid) as definition,
                       coalesce((
                         select string_agg(a.attname, ',' order by cols.ord)
                         from unnest(ix.indkey) with ordinality as cols(attnum, ord)
                         join pg_attribute a on a.attrelid = ix.indrelid and a.attnum = cols.attnum
                         where cols.attnum > 0
                       ), '') as columns
                from pg_index ix
                join pg_class t on t.oid = ix.indrelid
                join pg_class i on i.oid = ix.indexrelid
                join pg_namespace n on n.oid = t.relnamespace
                where n.nspname = ? and t.relname = ?
                order by ix.indisprimary desc, i.relname
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, schema);
            statement.setString(2, table);
            try (ResultSet rs = statement.executeQuery()) {
                List<Map<String, Object>> indexes = new ArrayList<>();
                while (rs.next()) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("name", rs.getString("name"));
                    item.put("unique", rs.getBoolean("unique_index"));
                    item.put("primary", rs.getBoolean("primary_index"));
                    item.put("definition", rs.getString("definition"));
                    item.put("columns", splitCsv(rs.getString("columns")));
                    indexes.add(item);
                }
                return indexes;
            }
        }
    }

    private List<Map<String, Object>> postgresRelations(Connection connection, String schema, String table) throws SQLException {
        String sql = """
                select con.conname as name,
                       case when n.nspname = ? and c.relname = ? then 'outgoing' else 'incoming' end as direction,
                       n.nspname as from_schema,
                       c.relname as from_table,
                       fn.nspname as to_schema,
                       fc.relname as to_table,
                       coalesce((
                         select string_agg(a.attname, ',' order by cols.ord)
                         from unnest(con.conkey) with ordinality as cols(attnum, ord)
                         join pg_attribute a on a.attrelid = con.conrelid and a.attnum = cols.attnum
                       ), '') as from_columns,
                       coalesce((
                         select string_agg(a.attname, ',' order by cols.ord)
                         from unnest(con.confkey) with ordinality as cols(attnum, ord)
                         join pg_attribute a on a.attrelid = con.confrelid and a.attnum = cols.attnum
                       ), '') as to_columns,
                       pg_get_constraintdef(con.oid) as definition
                from pg_constraint con
                join pg_class c on c.oid = con.conrelid
                join pg_namespace n on n.oid = c.relnamespace
                join pg_class fc on fc.oid = con.confrelid
                join pg_namespace fn on fn.oid = fc.relnamespace
                where con.contype = 'f'
                  and ((n.nspname = ? and c.relname = ?) or (fn.nspname = ? and fc.relname = ?))
                order by direction, con.conname
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, schema);
            statement.setString(2, table);
            statement.setString(3, schema);
            statement.setString(4, table);
            statement.setString(5, schema);
            statement.setString(6, table);
            try (ResultSet rs = statement.executeQuery()) {
                return relationRows(rs);
            }
        }
    }

    private List<Map<String, Object>> mysqlSchemas(Connection connection) throws SQLException {
        String sql = """
                select s.schema_name as name,
                       count(t.table_name) as table_count
                from information_schema.schemata s
                left join information_schema.tables t
                  on t.table_schema = s.schema_name and t.table_type in ('BASE TABLE', 'VIEW')
                where s.schema_name not in ('mysql', 'information_schema', 'performance_schema', 'sys')
                group by s.schema_name
                order by s.schema_name
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet rs = statement.executeQuery()) {
            return schemaRows(rs);
        }
    }

    private List<Map<String, Object>> mysqlTables(Connection connection, String schema, String query) throws SQLException {
        String sql = """
                select table_name as name,
                       case table_type when 'VIEW' then 'VIEW' else 'TABLE' end as type,
                       table_comment as comment,
                       table_rows as estimated_rows
                from information_schema.tables
                where table_schema = ?
                  and table_type in ('BASE TABLE', 'VIEW')
                  and (? = '' or table_name like ? or ifnull(table_comment, '') like ?)
                order by table_name
                """;
        String keyword = query == null ? "" : query.trim();
        String like = "%" + keyword + "%";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, schema);
            statement.setString(2, keyword);
            statement.setString(3, like);
            statement.setString(4, like);
            try (ResultSet rs = statement.executeQuery()) {
                return tableRows(rs);
            }
        }
    }

    private Map<String, Object> mysqlTable(Connection connection, String schema, String table) throws SQLException {
        String headerSql = """
                select table_name as name,
                       case table_type when 'VIEW' then 'VIEW' else 'TABLE' end as type,
                       table_comment as comment,
                       table_rows as estimated_rows
                from information_schema.tables
                where table_schema = ? and table_name = ?
                """;
        Map<String, Object> header;
        try (PreparedStatement statement = connection.prepareStatement(headerSql)) {
            statement.setString(1, schema);
            statement.setString(2, table);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                header = new LinkedHashMap<>();
                header.put("schema", schema);
                header.put("name", rs.getString("name"));
                header.put("type", rs.getString("type"));
                header.put("comment", blankToNull(rs.getString("comment")));
                header.put("estimatedRows", rs.getObject("estimated_rows") == null ? null : rs.getLong("estimated_rows"));
            }
        }
        List<Map<String, Object>> columns = mysqlColumns(connection, schema, table);
        header.put("columns", columns);
        header.put("constraints", mysqlConstraints(connection, schema, table));
        header.put("indexes", mysqlIndexes(connection, schema, table));
        header.put("relations", mysqlRelations(connection, schema, table));
        header.put("commentRelations", commentRelations(columns));
        return header;
    }

    private List<Map<String, Object>> mysqlColumns(Connection connection, String schema, String table) throws SQLException {
        String sql = """
                select ordinal_position as ordinal,
                       column_name as name,
                       column_type as type,
                       is_nullable as nullable,
                       column_default as default_value,
                       column_comment as comment,
                       column_key as column_key
                from information_schema.columns
                where table_schema = ? and table_name = ?
                order by ordinal_position
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, schema);
            statement.setString(2, table);
            try (ResultSet rs = statement.executeQuery()) {
                List<Map<String, Object>> columns = new ArrayList<>();
                while (rs.next()) {
                    Map<String, Object> column = new LinkedHashMap<>();
                    column.put("ordinal", rs.getInt("ordinal"));
                    column.put("name", rs.getString("name"));
                    column.put("type", rs.getString("type"));
                    column.put("nullable", "YES".equalsIgnoreCase(rs.getString("nullable")));
                    column.put("defaultValue", blankToNull(rs.getString("default_value")));
                    column.put("comment", blankToNull(rs.getString("comment")));
                    column.put("primaryKey", "PRI".equalsIgnoreCase(rs.getString("column_key")));
                    columns.add(column);
                }
                return columns;
            }
        }
    }

    private List<Map<String, Object>> mysqlConstraints(Connection connection, String schema, String table) throws SQLException {
        String sql = """
                select tc.constraint_name as name,
                       tc.constraint_type as type,
                       group_concat(kcu.column_name order by kcu.ordinal_position) as columns
                from information_schema.table_constraints tc
                left join information_schema.key_column_usage kcu
                  on kcu.constraint_schema = tc.constraint_schema
                 and kcu.constraint_name = tc.constraint_name
                 and kcu.table_schema = tc.table_schema
                 and kcu.table_name = tc.table_name
                where tc.table_schema = ? and tc.table_name = ?
                group by tc.constraint_name, tc.constraint_type
                order by tc.constraint_type, tc.constraint_name
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, schema);
            statement.setString(2, table);
            try (ResultSet rs = statement.executeQuery()) {
                List<Map<String, Object>> constraints = new ArrayList<>();
                while (rs.next()) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    String type = rs.getString("type");
                    List<String> columns = splitCsv(rs.getString("columns"));
                    item.put("name", rs.getString("name"));
                    item.put("type", type);
                    item.put("definition", type + (columns.isEmpty() ? "" : " (" + String.join(", ", columns) + ")"));
                    item.put("columns", columns);
                    constraints.add(item);
                }
                return constraints;
            }
        }
    }

    private List<Map<String, Object>> mysqlIndexes(Connection connection, String schema, String table) throws SQLException {
        String sql = """
                select index_name as name,
                       non_unique as non_unique,
                       group_concat(column_name order by seq_in_index) as columns,
                       index_type as index_type
                from information_schema.statistics
                where table_schema = ? and table_name = ?
                group by index_name, non_unique, index_type
                order by index_name
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, schema);
            statement.setString(2, table);
            try (ResultSet rs = statement.executeQuery()) {
                List<Map<String, Object>> indexes = new ArrayList<>();
                while (rs.next()) {
                    String name = rs.getString("name");
                    boolean unique = rs.getInt("non_unique") == 0;
                    List<String> columns = splitCsv(rs.getString("columns"));
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("name", name);
                    item.put("unique", unique);
                    item.put("primary", "PRIMARY".equalsIgnoreCase(name));
                    item.put("columns", columns);
                    item.put("definition", (unique ? "UNIQUE " : "") + rs.getString("index_type")
                            + " (" + String.join(", ", columns) + ")");
                    indexes.add(item);
                }
                return indexes;
            }
        }
    }

    private List<Map<String, Object>> mysqlRelations(Connection connection, String schema, String table) throws SQLException {
        String sql = """
                select kcu.constraint_name as name,
                       case when kcu.table_schema = ? and kcu.table_name = ? then 'outgoing' else 'incoming' end as direction,
                       kcu.table_schema as from_schema,
                       kcu.table_name as from_table,
                       kcu.referenced_table_schema as to_schema,
                       kcu.referenced_table_name as to_table,
                       group_concat(kcu.column_name order by kcu.ordinal_position) as from_columns,
                       group_concat(kcu.referenced_column_name order by kcu.ordinal_position) as to_columns,
                       rc.update_rule as update_rule,
                       rc.delete_rule as delete_rule
                from information_schema.key_column_usage kcu
                join information_schema.referential_constraints rc
                  on rc.constraint_schema = kcu.constraint_schema
                 and rc.constraint_name = kcu.constraint_name
                where kcu.referenced_table_name is not null
                  and ((kcu.table_schema = ? and kcu.table_name = ?)
                    or (kcu.referenced_table_schema = ? and kcu.referenced_table_name = ?))
                group by kcu.constraint_name, direction, kcu.table_schema, kcu.table_name,
                         kcu.referenced_table_schema, kcu.referenced_table_name, rc.update_rule, rc.delete_rule
                order by direction, kcu.constraint_name
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, schema);
            statement.setString(2, table);
            statement.setString(3, schema);
            statement.setString(4, table);
            statement.setString(5, schema);
            statement.setString(6, table);
            try (ResultSet rs = statement.executeQuery()) {
                List<Map<String, Object>> relations = new ArrayList<>();
                while (rs.next()) {
                    Map<String, Object> item = relationMap(rs);
                    item.put("definition", "FOREIGN KEY (" + String.join(", ", splitCsv(rs.getString("from_columns")))
                            + ") REFERENCES " + rs.getString("to_schema") + "." + rs.getString("to_table")
                            + " (" + String.join(", ", splitCsv(rs.getString("to_columns"))) + ")"
                            + " ON UPDATE " + rs.getString("update_rule")
                            + " ON DELETE " + rs.getString("delete_rule"));
                    relations.add(item);
                }
                return relations;
            }
        }
    }

    private List<Map<String, Object>> postgresSearchColumns(Connection connection, String keyword) throws SQLException {
        String sql = """
                select n.nspname as schema_name,
                       c.relname as table_name,
                       a.attname as column_name,
                       col_description(a.attrelid, a.attnum) as column_comment,
                       obj_description(c.oid, 'pg_class') as table_comment,
                       case c.relkind
                         when 'v' then 'VIEW'
                         when 'm' then 'MATERIALIZED VIEW'
                         when 'p' then 'PARTITIONED TABLE'
                         else 'TABLE'
                       end as type
                from pg_attribute a
                join pg_class c on c.oid = a.attrelid
                join pg_namespace n on n.oid = c.relnamespace
                where n.nspname not in ('pg_catalog', 'information_schema')
                  and n.nspname not like 'pg_toast%'
                  and n.nspname not like 'pg_temp%'
                  and c.relkind in ('r','p','v','m')
                  and a.attnum > 0
                  and not a.attisdropped
                  and (a.attname ilike ? or coalesce(col_description(a.attrelid, a.attnum), '') ilike ?)
                order by n.nspname, c.relname, a.attnum
                limit 80
                """;
        String like = "%" + keyword + "%";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, like);
            statement.setString(2, like);
            try (ResultSet rs = statement.executeQuery()) {
                return columnHits(rs);
            }
        }
    }

    private List<Map<String, Object>> postgresListColumns(Connection connection) throws SQLException {
        String sql = """
                select n.nspname as schema_name,
                       c.relname as table_name,
                       a.attname as column_name,
                       col_description(a.attrelid, a.attnum) as column_comment,
                       obj_description(c.oid, 'pg_class') as table_comment,
                       case c.relkind
                         when 'v' then 'VIEW'
                         when 'm' then 'MATERIALIZED VIEW'
                         when 'p' then 'PARTITIONED TABLE'
                         else 'TABLE'
                       end as type
                from pg_attribute a
                join pg_class c on c.oid = a.attrelid
                join pg_namespace n on n.oid = c.relnamespace
                where n.nspname not in ('pg_catalog', 'information_schema')
                  and n.nspname not like 'pg_toast%'
                  and n.nspname not like 'pg_temp%'
                  and c.relkind in ('r','p','v','m')
                  and a.attnum > 0
                  and not a.attisdropped
                order by n.nspname, c.relname, a.attnum
                limit 30000
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet rs = statement.executeQuery()) {
            return columnHits(rs);
        }
    }

    private List<Map<String, Object>> mysqlSearchColumns(Connection connection, String keyword) throws SQLException {
        String sql = """
                select c.table_schema as schema_name,
                       c.table_name as table_name,
                       c.column_name as column_name,
                       c.column_comment as column_comment,
                       t.table_comment as table_comment,
                       case t.table_type when 'VIEW' then 'VIEW' else 'TABLE' end as type
                from information_schema.columns c
                join information_schema.tables t
                  on t.table_schema = c.table_schema and t.table_name = c.table_name
                where c.table_schema not in ('mysql', 'information_schema', 'performance_schema', 'sys')
                  and (c.column_name like ? or ifnull(c.column_comment, '') like ?)
                order by c.table_schema, c.table_name, c.ordinal_position
                limit 80
                """;
        String like = "%" + keyword + "%";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, like);
            statement.setString(2, like);
            try (ResultSet rs = statement.executeQuery()) {
                return columnHits(rs);
            }
        }
    }

    private List<Map<String, Object>> mysqlListColumns(Connection connection) throws SQLException {
        String sql = """
                select c.table_schema as schema_name,
                       c.table_name as table_name,
                       c.column_name as column_name,
                       c.column_comment as column_comment,
                       t.table_comment as table_comment,
                       case t.table_type when 'VIEW' then 'VIEW' else 'TABLE' end as type
                from information_schema.columns c
                join information_schema.tables t
                  on t.table_schema = c.table_schema and t.table_name = c.table_name
                where c.table_schema not in ('mysql', 'information_schema', 'performance_schema', 'sys')
                order by c.table_schema, c.table_name, c.ordinal_position
                limit 30000
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet rs = statement.executeQuery()) {
            return columnHits(rs);
        }
    }

    private List<Map<String, Object>> genericSearchColumns(Connection connection, String keyword) throws SQLException {
        String needle = keyword.toLowerCase(Locale.ROOT);
        List<Map<String, Object>> hits = new ArrayList<>();
        DatabaseMetaData meta = connection.getMetaData();
        String dialect = dialect(meta.getURL());
        try (ResultSet schemas = meta.getSchemas()) {
            while (schemas.next() && hits.size() < 80) {
                String schema = schemas.getString("TABLE_SCHEM");
                if (!usableSchema(schema, dialect)) {
                    continue;
                }
                try (ResultSet columns = meta.getColumns(connection.getCatalog(), schema, "%", "%")) {
                    while (columns.next() && hits.size() < 80) {
                        String column = columns.getString("COLUMN_NAME");
                        String comment = blankToNull(columns.getString("REMARKS"));
                        boolean nameHit = column != null && column.toLowerCase(Locale.ROOT).contains(needle);
                        boolean commentHit = comment != null && comment.toLowerCase(Locale.ROOT).contains(needle);
                        if (!nameHit && !commentHit) {
                            continue;
                        }
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("schema", schema);
                        item.put("table", columns.getString("TABLE_NAME"));
                        item.put("column", column);
                        item.put("comment", comment);
                        item.put("tableComment", null);
                        item.put("type", "TABLE");
                        hits.add(item);
                    }
                }
            }
        }
        return hits;
    }

    private List<Map<String, Object>> genericListColumns(Connection connection) throws SQLException {
        List<Map<String, Object>> hits = new ArrayList<>();
        DatabaseMetaData meta = connection.getMetaData();
        String dialect = dialect(meta.getURL());
        try (ResultSet schemas = meta.getSchemas()) {
            while (schemas.next() && hits.size() < 30000) {
                String schema = schemas.getString("TABLE_SCHEM");
                if (!usableSchema(schema, dialect)) {
                    continue;
                }
                try (ResultSet columns = meta.getColumns(connection.getCatalog(), schema, "%", "%")) {
                    while (columns.next() && hits.size() < 30000) {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("schema", schema);
                        item.put("table", columns.getString("TABLE_NAME"));
                        item.put("column", columns.getString("COLUMN_NAME"));
                        item.put("comment", blankToNull(columns.getString("REMARKS")));
                        item.put("tableComment", null);
                        item.put("type", "TABLE");
                        hits.add(item);
                    }
                }
            }
        }
        return hits;
    }

    private List<Map<String, Object>> columnHits(ResultSet rs) throws SQLException {
        List<Map<String, Object>> hits = new ArrayList<>();
        while (rs.next()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("schema", rs.getString("schema_name"));
            item.put("table", rs.getString("table_name"));
            item.put("column", rs.getString("column_name"));
            item.put("comment", blankToNull(rs.getString("column_comment")));
            item.put("tableComment", blankToNull(rs.getString("table_comment")));
            item.put("type", rs.getString("type"));
            hits.add(item);
        }
        return hits;
    }

    private List<Map<String, Object>> genericSchemas(Connection connection) throws SQLException {
        DatabaseMetaData meta = connection.getMetaData();
        Map<String, Integer> counts = new LinkedHashMap<>();
        try (ResultSet schemas = meta.getSchemas()) {
            while (schemas.next()) {
                String name = schemas.getString("TABLE_SCHEM");
                if (usableSchema(name, dialect(connection.getMetaData().getURL()))) {
                    counts.putIfAbsent(name, 0);
                }
            }
        }
        try (ResultSet tables = meta.getTables(connection.getCatalog(), null, "%", new String[]{"TABLE", "VIEW"})) {
            while (tables.next()) {
                String schema = firstNonBlank(tables.getString("TABLE_SCHEM"), tables.getString("TABLE_CAT"), "default");
                if (usableSchema(schema, dialect(connection.getMetaData().getURL()))) {
                    counts.put(schema, counts.getOrDefault(schema, 0) + 1);
                }
            }
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        counts.forEach((name, count) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", name);
            item.put("tableCount", count);
            rows.add(item);
        });
        return rows;
    }

    private List<Map<String, Object>> genericTables(Connection connection, String schema, String query) throws SQLException {
        String keyword = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        List<Map<String, Object>> tables = new ArrayList<>();
        DatabaseMetaData meta = connection.getMetaData();
        try (ResultSet rs = meta.getTables(connection.getCatalog(), schema, "%", new String[]{"TABLE", "VIEW"})) {
            while (rs.next()) {
                String name = rs.getString("TABLE_NAME");
                String comment = blankToNull(rs.getString("REMARKS"));
                if (!keyword.isEmpty()
                        && (name == null || !name.toLowerCase(Locale.ROOT).contains(keyword))
                        && (comment == null || !comment.toLowerCase(Locale.ROOT).contains(keyword))) {
                    continue;
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("name", name);
                item.put("type", rs.getString("TABLE_TYPE"));
                item.put("comment", comment);
                item.put("estimatedRows", null);
                tables.add(item);
            }
        }
        return tables;
    }

    private Map<String, Object> genericTable(Connection connection, String schema, String table) throws SQLException {
        DatabaseMetaData meta = connection.getMetaData();
        Map<String, Object> header = null;
        try (ResultSet rs = meta.getTables(connection.getCatalog(), schema, table, new String[]{"TABLE", "VIEW"})) {
            if (rs.next()) {
                header = new LinkedHashMap<>();
                header.put("schema", schema);
                header.put("name", rs.getString("TABLE_NAME"));
                header.put("type", rs.getString("TABLE_TYPE"));
                header.put("comment", blankToNull(rs.getString("REMARKS")));
                header.put("estimatedRows", null);
            }
        }
        if (header == null) {
            return null;
        }
        Set<String> primaryKeys = new LinkedHashSet<>();
        try (ResultSet rs = meta.getPrimaryKeys(connection.getCatalog(), schema, table)) {
            while (rs.next()) {
                primaryKeys.add(rs.getString("COLUMN_NAME"));
            }
        }
        List<Map<String, Object>> columns = new ArrayList<>();
        try (ResultSet rs = meta.getColumns(connection.getCatalog(), schema, table, "%")) {
            while (rs.next()) {
                Map<String, Object> column = new LinkedHashMap<>();
                column.put("ordinal", rs.getInt("ORDINAL_POSITION"));
                column.put("name", rs.getString("COLUMN_NAME"));
                column.put("type", rs.getString("TYPE_NAME"));
                column.put("nullable", rs.getInt("NULLABLE") != DatabaseMetaData.columnNoNulls);
                column.put("defaultValue", blankToNull(rs.getString("COLUMN_DEF")));
                column.put("comment", blankToNull(rs.getString("REMARKS")));
                column.put("primaryKey", primaryKeys.contains(rs.getString("COLUMN_NAME")));
                columns.add(column);
            }
        }
        header.put("columns", columns);
        header.put("constraints", genericConstraints(meta, connection.getCatalog(), schema, table, primaryKeys));
        header.put("indexes", genericIndexes(meta, connection.getCatalog(), schema, table));
        header.put("relations", genericRelations(meta, connection.getCatalog(), schema, table));
        header.put("commentRelations", commentRelations(columns));
        return header;
    }

    private List<Map<String, Object>> genericConstraints(DatabaseMetaData meta, String catalog, String schema, String table,
                                                         Set<String> primaryKeys) throws SQLException {
        List<Map<String, Object>> constraints = new ArrayList<>();
        if (!primaryKeys.isEmpty()) {
            Map<String, Object> pk = new LinkedHashMap<>();
            pk.put("name", "PRIMARY");
            pk.put("type", "PRIMARY KEY");
            pk.put("columns", new ArrayList<>(primaryKeys));
            pk.put("definition", "PRIMARY KEY (" + String.join(", ", primaryKeys) + ")");
            constraints.add(pk);
        }
        try (ResultSet rs = meta.getImportedKeys(catalog, schema, table)) {
            Map<String, List<String>> grouped = new LinkedHashMap<>();
            while (rs.next()) {
                grouped.computeIfAbsent(rs.getString("FK_NAME"), ignored -> new ArrayList<>()).add(rs.getString("FKCOLUMN_NAME"));
            }
            grouped.forEach((name, columns) -> {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("name", name);
                item.put("type", "FOREIGN KEY");
                item.put("columns", columns);
                item.put("definition", "FOREIGN KEY (" + String.join(", ", columns) + ")");
                constraints.add(item);
            });
        }
        return constraints;
    }

    private List<Map<String, Object>> genericIndexes(DatabaseMetaData meta, String catalog, String schema, String table)
            throws SQLException {
        Map<String, Map<String, Object>> grouped = new LinkedHashMap<>();
        try (ResultSet rs = meta.getIndexInfo(catalog, schema, table, false, true)) {
            while (rs.next()) {
                String name = rs.getString("INDEX_NAME");
                if (name == null) {
                    continue;
                }
                Map<String, Object> item = grouped.computeIfAbsent(name, ignored -> {
                    Map<String, Object> created = new LinkedHashMap<>();
                    created.put("name", name);
                    created.put("unique", false);
                    created.put("primary", false);
                    created.put("columns", new ArrayList<String>());
                    created.put("definition", name);
                    return created;
                });
                try {
                    item.put("unique", !rs.getBoolean("NON_UNIQUE"));
                } catch (SQLException ignored) {
                    // keep default
                }
                @SuppressWarnings("unchecked")
                List<String> columns = (List<String>) item.get("columns");
                String column = rs.getString("COLUMN_NAME");
                if (column != null) {
                    columns.add(column);
                }
            }
        }
        grouped.values().forEach(item -> {
            @SuppressWarnings("unchecked")
            List<String> columns = (List<String>) item.get("columns");
            item.put("definition", item.get("name") + " (" + String.join(", ", columns) + ")");
        });
        return new ArrayList<>(grouped.values());
    }

    private List<Map<String, Object>> genericRelations(DatabaseMetaData meta, String catalog, String schema, String table)
            throws SQLException {
        List<Map<String, Object>> relations = new ArrayList<>();
        try (ResultSet rs = meta.getImportedKeys(catalog, schema, table)) {
            relations.addAll(genericRelationRows(rs, "outgoing"));
        }
        try (ResultSet rs = meta.getExportedKeys(catalog, schema, table)) {
            relations.addAll(genericRelationRows(rs, "incoming"));
        }
        return relations;
    }

    private List<Map<String, Object>> genericRelationRows(ResultSet rs, String direction) throws SQLException {
        Map<String, Map<String, Object>> grouped = new LinkedHashMap<>();
        while (rs.next()) {
            String name = firstNonBlank(rs.getString("FK_NAME"), "FK");
            Map<String, Object> item = grouped.computeIfAbsent(name, ignored -> {
                Map<String, Object> created = new LinkedHashMap<>();
                created.put("name", name);
                created.put("direction", direction);
                created.put("fromColumns", new ArrayList<String>());
                created.put("toColumns", new ArrayList<String>());
                return created;
            });
            try {
                item.put("fromSchema", firstNonBlank(rs.getString("FKTABLE_SCHEM"), rs.getString("FKTABLE_CAT")));
                item.put("fromTable", rs.getString("FKTABLE_NAME"));
                item.put("toSchema", firstNonBlank(rs.getString("PKTABLE_SCHEM"), rs.getString("PKTABLE_CAT")));
                item.put("toTable", rs.getString("PKTABLE_NAME"));
            } catch (SQLException ignored) {
                // keep previously captured names
            }
            @SuppressWarnings("unchecked")
            List<String> fromColumns = (List<String>) item.get("fromColumns");
            @SuppressWarnings("unchecked")
            List<String> toColumns = (List<String>) item.get("toColumns");
            fromColumns.add(rs.getString("FKCOLUMN_NAME"));
            toColumns.add(rs.getString("PKCOLUMN_NAME"));
        }
        grouped.values().forEach(item -> item.put("definition",
                item.get("fromSchema") + "." + item.get("fromTable") + " -> " + item.get("toSchema") + "." + item.get("toTable")));
        return new ArrayList<>(grouped.values());
    }

    private List<Map<String, Object>> schemaRows(ResultSet rs) throws SQLException {
        List<Map<String, Object>> rows = new ArrayList<>();
        while (rs.next()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", rs.getString("name"));
            item.put("tableCount", rs.getInt("table_count"));
            rows.add(item);
        }
        return rows;
    }

    private List<Map<String, Object>> tableRows(ResultSet rs) throws SQLException {
        List<Map<String, Object>> rows = new ArrayList<>();
        while (rs.next()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", rs.getString("name"));
            item.put("type", rs.getString("type"));
            item.put("comment", blankToNull(rs.getString("comment")));
            Object estimated = rs.getObject("estimated_rows");
            item.put("estimatedRows", estimated == null ? null : rs.getLong("estimated_rows"));
            rows.add(item);
        }
        return rows;
    }

    private List<Map<String, Object>> relationRows(ResultSet rs) throws SQLException {
        List<Map<String, Object>> relations = new ArrayList<>();
        while (rs.next()) {
            Map<String, Object> item = relationMap(rs);
            item.put("definition", rs.getString("definition"));
            relations.add(item);
        }
        return relations;
    }

    private Map<String, Object> relationMap(ResultSet rs) throws SQLException {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("name", rs.getString("name"));
        item.put("direction", rs.getString("direction"));
        item.put("fromSchema", rs.getString("from_schema"));
        item.put("fromTable", rs.getString("from_table"));
        item.put("toSchema", rs.getString("to_schema"));
        item.put("toTable", rs.getString("to_table"));
        item.put("fromColumns", splitCsv(rs.getString("from_columns")));
        item.put("toColumns", splitCsv(rs.getString("to_columns")));
        return item;
    }

    private List<Map<String, Object>> commentRelations(List<Map<String, Object>> columns) {
        List<Map<String, Object>> relations = new ArrayList<>();
        for (Map<String, Object> column : columns) {
            String comment = column.get("comment") == null ? "" : String.valueOf(column.get("comment"));
            Matcher matcher = COMMENT_RELATION.matcher(comment);
            while (matcher.find()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("column", column.get("name"));
                item.put("target", matcher.group(1));
                item.put("comment", comment);
                relations.add(item);
            }
        }
        return relations;
    }

    private Map<String, Object> datasourceInfo(Datasource source, String dialect) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("datasourceId", source.id());
        out.put("datasourceName", source.name());
        out.put("dialect", dialect);
        return out;
    }

    private Datasource required(long datasourceId) {
        return datasources.findById(datasourceId).orElseThrow(() -> new NoSuchElementException("数据源不存在"));
    }

    private Connection open(Datasource source) throws SQLException {
        String url = JdbcDrivers.requireUrl(source.jdbcUrl());
        String driver = JdbcDrivers.resolve(url, source.driverClass());
        try {
            Class.forName(driver);
        } catch (ClassNotFoundException ex) {
            throw new IllegalArgumentException("找不到驱动：" + driver);
        }
        Properties properties = new Properties();
        properties.setProperty("user", source.username() == null ? "" : source.username());
        properties.setProperty("password", cipher.decrypt(source.passwordEnc()));
        properties.setProperty("connectTimeout", "5000");
        properties.setProperty("socketTimeout", "30000");
        return DriverManager.getConnection(url, properties);
    }

    private static String dialect(String jdbcUrl) {
        String url = jdbcUrl == null ? "" : jdbcUrl.toLowerCase(Locale.ROOT);
        if (url.startsWith("jdbc:postgresql:")) {
            return "postgres";
        }
        if (url.startsWith("jdbc:mysql:")) {
            return "mysql";
        }
        if (url.startsWith("jdbc:sqlserver:")) {
            return "sqlserver";
        }
        if (url.startsWith("jdbc:oracle:")) {
            return "oracle";
        }
        return "generic";
    }

    private static boolean usableSchema(String name, String dialect) {
        if (name == null || name.isBlank()) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        if ("postgres".equals(dialect)) {
            return !PG_SYSTEM.contains(lower) && !lower.startsWith("pg_toast") && !lower.startsWith("pg_temp");
        }
        if ("mysql".equals(dialect)) {
            return !MYSQL_SYSTEM.contains(lower);
        }
        return true;
    }

    private static String requireName(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(label + "不能为空");
        }
        String name = value.trim();
        if (name.length() > 128) {
            throw new IllegalArgumentException(label + "过长");
        }
        return name;
    }

    private static String constraintType(String type) {
        return switch (type == null ? "" : type) {
            case "p" -> "PRIMARY KEY";
            case "u" -> "UNIQUE";
            case "f" -> "FOREIGN KEY";
            case "c" -> "CHECK";
            case "x" -> "EXCLUDE";
            default -> type;
        };
    }

    private static List<String> splitCsv(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        List<String> items = new ArrayList<>();
        for (String part : value.split(",")) {
            if (!part.isBlank()) {
                items.add(part.trim());
            }
        }
        return items;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }
}
