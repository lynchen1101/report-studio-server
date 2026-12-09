package com.reportstudio.sql;

import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.Statements;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;

import java.util.Locale;
import java.util.regex.Pattern;

public final class SqlGuard {
    private static final Pattern FOR_UPDATE = Pattern.compile("(?i)\\bfor\\s+update\\b");
    private static final Pattern INTO_FILE = Pattern.compile("(?i)\\binto\\s+(outfile|dumpfile)\\b");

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
}
