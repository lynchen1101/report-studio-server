package com.reportstudio.sql;

import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.Statements;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.util.TablesNamesFinder;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

public final class SqlGuard {
    private static final Pattern FOR_UPDATE = Pattern.compile("(?i)\\bfor\\s+update\\b");
    private static final Pattern INTO_FILE = Pattern.compile("(?i)\\binto\\s+(outfile|dumpfile)\\b");
    private static final Pattern DANGEROUS_FUNCTIONS = Pattern.compile(
            "(?i)(?:pg_catalog\\s*\\.\\s*)?\\b("
                    + "pg_read_file|pg_read_binary_file|pg_ls_dir|pg_ls_logdir|pg_ls_waldir|"
                    + "pg_ls_archive_statusdir|pg_ls_tmpdir|pg_stat_file|lo_import|lo_export|"
                    + "dblink|dblink_exec|pg_sleep|pg_terminate_backend|pg_cancel_backend|"
                    + "pg_reload_conf|pg_rotate_logfile|pg_advisory_lock|pg_advisory_xact_lock|"
                    + "pg_try_advisory_lock|pg_try_advisory_xact_lock|pg_stat_get_activity"
                    + ")\\s*\\("
    );
    private static final Set<String> SYSTEM_SCHEMAS = Set.of(
            "pg_catalog", "information_schema", "mysql", "performance_schema", "sys"
    );

    private SqlGuard() {
    }

    public static String validate(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("SQL 不能为空");
        }
        String sql = raw.trim();
        while (sql.endsWith(";")) {
            sql = sql.substring(0, sql.length() - 1).trim();
        }
        if (sql.isEmpty()) {
            throw new IllegalArgumentException("SQL 不能为空");
        }
        String parsedSql = NamedSql.prepare(sql).sql();
        Statements statements;
        try {
            statements = CCJSqlParserUtil.parseStatements(parsedSql);
        } catch (Exception ex) {
            throw new IllegalArgumentException("SQL 无法解析：" + ex.getMessage());
        }
        if (statements.getStatements().size() != 1) {
            throw new IllegalArgumentException("只允许单条查询");
        }
        Statement statement = statements.getStatements().get(0);
        if (!(statement instanceof Select select)) {
            throw new IllegalArgumentException("只允许 SELECT 查询");
        }
        if (select.getSelectBody() instanceof PlainSelect plain
                && plain.getIntoTables() != null
                && !plain.getIntoTables().isEmpty()) {
            throw new IllegalArgumentException("不允许 SELECT INTO");
        }
        String rendered = statement.toString();
        if (FOR_UPDATE.matcher(rendered).find() || INTO_FILE.matcher(sql).find()) {
            throw new IllegalArgumentException("不允许带锁或写出文件的查询");
        }
        if (rendered.toLowerCase(Locale.ROOT).contains(" into outfile")) {
            throw new IllegalArgumentException("不允许写出文件的查询");
        }
        return sql;
    }

    public static String validateForAsk(String raw) {
        String sql = validate(raw);
        Statement statement;
        try {
            statement = CCJSqlParserUtil.parse(NamedSql.prepare(sql).sql());
        } catch (Exception ex) {
            throw new IllegalArgumentException("SQL 无法解析：" + ex.getMessage());
        }
        String rendered = statement.toString().replaceAll("'(?:''|[^'])*'", "''");
        if (DANGEROUS_FUNCTIONS.matcher(rendered).find()) {
            throw new IllegalArgumentException("探索 SQL 不允许调用系统或文件相关函数");
        }
        List<String> tables = new TablesNamesFinder().getTableList(statement);
        for (String table : tables) {
            if (systemTable(table)) {
                throw new IllegalArgumentException("探索 SQL 不允许访问系统表：" + table);
            }
        }
        return sql;
    }

    private static boolean systemTable(String raw) {
        String normalized = raw.replace("\"", "").replace("`", "").toLowerCase(Locale.ROOT);
        String[] parts = normalized.split("\\.");
        for (int i = 0; i < parts.length - 1; i++) {
            if (SYSTEM_SCHEMAS.contains(parts[i])) {
                return true;
            }
        }
        String name = parts[parts.length - 1];
        if (parts.length == 1 && name.startsWith("pg_")) {
            return true;
        }
        return name.startsWith("xp_");
    }
}
