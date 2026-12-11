package com.reportstudio.repo;

import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
@org.springframework.context.annotation.DependsOn("dataSourceScriptDatabaseInitializer")
public class SchemaMigrator {
    private final JdbcTemplate jdbc;
    private boolean postgres;

    public SchemaMigrator(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @PostConstruct
    public void migrate() {
        postgres = Boolean.TRUE.equals(jdbc.execute((ConnectionCallback<Boolean>) connection ->
                connection.getMetaData().getDatabaseProductName().toLowerCase().contains("postgresql")));
        if (postgres) {
            ensureUpdatedAtTriggers();
            linkDatasetsAlreadyUsed();
            return;
        }
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS rs_category (
                  id BIGINT PRIMARY KEY AUTO_INCREMENT,
                  name VARCHAR(64) NOT NULL,
                  sort_no INT NOT NULL DEFAULT 0,
                  UNIQUE KEY uk_category_name (name)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
        addColumn("rs_category", "parent_id", "BIGINT NULL");
        dropIndex("rs_category", "uk_category_name");
        addColumn("rs_report", "category_id", "BIGINT NULL");
        addColumn("rs_report", "deleted_at", "TIMESTAMP NULL");
        addColumn("rs_dataset", "kind", "VARCHAR(16) NOT NULL DEFAULT 'sql'");
        jdbc.execute("alter table rs_dataset modify datasource_id BIGINT NULL");
        jdbc.execute("alter table rs_dataset modify sql_text MEDIUMTEXT NOT NULL");
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS rs_report_dataset (
                  report_id BIGINT NOT NULL,
                  dataset_id BIGINT NOT NULL,
                  PRIMARY KEY (report_id, dataset_id),
                  CONSTRAINT fk_report_dataset_report FOREIGN KEY (report_id) REFERENCES rs_report (id) ON DELETE CASCADE,
                  CONSTRAINT fk_report_dataset_dataset FOREIGN KEY (dataset_id) REFERENCES rs_dataset (id) ON DELETE CASCADE
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
        linkDatasetsAlreadyUsed();
    }

    private void linkDatasetsAlreadyUsed() {
        Pattern named = Pattern.compile("\"(?:dataset|masterDataset|detailDataset)\"\\s*:\\s*\"([A-Za-z_][A-Za-z0-9_]*)\"");
        Pattern dotted = Pattern.compile("([A-Za-z_][A-Za-z0-9_]*)\\s*\\.\\s*[A-Za-z_][A-Za-z0-9_]*");
        List<Map<String, Object>> reports = jdbc.queryForList("select id, template_json from rs_report");
        for (Map<String, Object> report : reports) {
            Object raw = report.get("template_json");
            if (raw == null) {
                continue;
            }
            String json = String.valueOf(raw);
            Set<String> names = new LinkedHashSet<>();
            collect(named, json, names);
            collect(dotted, json, names);
            Number reportId = (Number) report.get("id");
            for (String name : names) {
                String sql = postgres
                        ? """
                        insert into rs_report_dataset(report_id, dataset_id)
                        select ?, id from rs_dataset where name = ?
                        on conflict (report_id, dataset_id) do nothing
                        """
                        : """
                        insert ignore into rs_report_dataset(report_id, dataset_id)
                        select ?, id from rs_dataset where name = ?
                        """;
                jdbc.update(sql, reportId.longValue(), name);
            }
        }
    }

    private void ensureUpdatedAtTriggers() {
        Number functions = jdbc.queryForObject("""
                select count(*) from pg_proc p
                join pg_namespace n on n.oid = p.pronamespace
                where n.nspname = current_schema() and p.proname = 'rs_set_updated_at'
                """, Number.class);
        if (functions == null || functions.longValue() == 0) {
            jdbc.execute("""
                    create function rs_set_updated_at()
                    returns trigger
                    language plpgsql
                    as $fn$
                    begin
                      new.updated_at = current_timestamp;
                      return new;
                    end;
                    $fn$
                    """);
        }
        for (String table : new String[]{"rs_report", "rs_dataset", "rs_datasource"}) {
            String trigger = "trg_" + table + "_updated";
            Number count = jdbc.queryForObject("""
                    select count(*) from pg_trigger t
                    join pg_class c on c.oid = t.tgrelid
                    join pg_namespace n on n.oid = c.relnamespace
                    where n.nspname = current_schema() and c.relname = ? and t.tgname = ? and not t.tgisinternal
                    """, Number.class, table, trigger);
            if (count == null || count.longValue() == 0) {
                jdbc.execute("create trigger " + trigger + " before update on " + table
                        + " for each row execute function rs_set_updated_at()");
            }
        }
    }

    private static void collect(Pattern pattern, String json, Set<String> names) {
        Matcher matcher = pattern.matcher(json);
        while (matcher.find()) {
            names.add(matcher.group(1));
        }
    }

    private void dropIndex(String table, String index) {
        Integer count = jdbc.queryForObject("""
                select count(*) from information_schema.statistics
                where table_schema = database() and table_name = ? and index_name = ?
                """, Integer.class, table, index);
        if (count != null && count > 0) {
            jdbc.execute("alter table " + table + " drop index " + index);
        }
    }

    private void addColumn(String table, String column, String definition) {
        Integer count = jdbc.queryForObject("""
                select count(*) from information_schema.columns
                where table_schema = database() and table_name = ? and column_name = ?
                """, Integer.class, table, column);
        if (count == null || count == 0) {
            jdbc.execute("alter table " + table + " add column " + column + " " + definition);
        }
    }
}
