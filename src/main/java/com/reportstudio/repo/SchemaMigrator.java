package com.reportstudio.repo;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
    private static final Logger LOG = LoggerFactory.getLogger(SchemaMigrator.class);
    private final JdbcTemplate jdbc;
    private boolean postgres;

    public SchemaMigrator(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @PostConstruct
    public void migrate() {
        postgres = Boolean.TRUE.equals(jdbc.execute((ConnectionCallback<Boolean>) connection ->
                connection.getMetaData().getDatabaseProductName().toLowerCase().contains("postgresql")));
        ensureUserTable();
        ensureReportParamTable();
        if (postgres) {
            ensureUpdatedAtTriggers();
            ensureReportPresentation();
            ensureMpsObjects();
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
        ensureMpsQuietly("数据集", this::ensureMpsDatasets);
        ensureReportPresentation();
        linkDatasetsAlreadyUsed();
    }

    private void ensureMpsObjects() {
        ensureMpsQuietly("视图", this::ensureMpsViews);
        ensureMpsQuietly("数据集", this::ensureMpsDatasets);
    }

    private void ensureMpsQuietly(String name, Runnable action) {
        try {
            action.run();
        } catch (Exception ex) {
            LOG.warn("MPS {}初始化失败，已跳过，不影响主服务启动：{}", name, ex.getMessage());
        }
    }

    private void ensureMpsViews() {
        jdbc.execute("""
                CREATE OR REPLACE VIEW mps_v_plan_effectiveness AS
                SELECT
                  t.id,
                  t.entity,
                  to_char(t.period_date, 'YYYY-MM-DD') AS "periodDate",
                  t.period_label AS "periodLabel",
                  to_char(t.updated_at, 'YYYY-MM-DD HH24:MI:SS') AS "updatedAt",
                  t.meta,
                  t.kpi,
                  t.weekly_compare AS "weeklyCompare",
                  t.effectiveness_distribution AS "effectivenessDistribution",
                  t.deviation_types AS "deviationTypes",
                  COALESCE((
                    SELECT jsonb_agg(jsonb_build_object(
                      'code', p.project_code,
                      'materialCount', p.material_count,
                      'validity', p.validity,
                      'qtyDiff', p.qty_diff_pct,
                      'qtyDiffAmount', p.qty_diff_amount,
                      'mainTotal', p.main_total,
                      'procTotal', p.proc_total,
                      'rhythmShift', p.rhythm_shift,
                      'deviationType', p.deviation_type,
                      'mainBars', jsonb_build_array(p.main_w1, p.main_w2, p.main_w3, p.main_w4),
                      'procBars', jsonb_build_array(p.proc_w1, p.proc_w2, p.proc_w3, p.proc_w4)
                    ) ORDER BY p.id)
                    FROM mps_effectiveness_project p
                    WHERE p.snapshot_id = t.id
                  ), '[]'::jsonb) AS "projects",
                  COALESCE((
                    SELECT jsonb_object_agg(pm.project_code, pm.rows_json)
                    FROM (
                      SELECT m.project_code, jsonb_agg(jsonb_build_object(
                        'id', m.id,
                        'code', m.material_code,
                        'desc', m.material_desc,
                        'project', m.project_code,
                        'planner', m.planner,
                        'planQty', m.plan_qty,
                        'grade', m.grade,
                        'validity', m.validity,
                        'main', jsonb_build_array(m.main_w1, m.main_w2, m.main_w3, m.main_w4),
                        'proc', jsonb_build_array(m.proc_w1, m.proc_w2, m.proc_w3, m.proc_w4),
                        'cumulative', jsonb_build_array(m.cum_w1, m.cum_w2, m.cum_w3, m.cum_w4),
                        'qtyDiff', m.qty_diff_pct,
                        'deviation', m.deviation_type,
                        'deviationColor', m.deviation_color,
                        'wip', m.wip_qty,
                        'adjust', m.adjust_qty,
                        'factory', m.factory,
                        'hasVolume', m.has_volume
                      ) ORDER BY m.id) AS rows_json
                      FROM mps_effectiveness_material m
                      WHERE m.snapshot_id = t.id
                      GROUP BY m.project_code
                    ) pm
                  ), '{}'::jsonb) AS "projectMaterials",
                  COALESCE((
                    SELECT jsonb_agg(jsonb_build_object(
                      'id', m.id,
                      'code', m.material_code,
                      'desc', m.material_desc,
                      'project', m.project_code,
                      'planner', m.planner,
                      'planQty', m.plan_qty,
                      'grade', m.grade,
                      'validity', m.validity,
                      'main', jsonb_build_array(m.main_w1, m.main_w2, m.main_w3, m.main_w4),
                      'proc', jsonb_build_array(m.proc_w1, m.proc_w2, m.proc_w3, m.proc_w4),
                      'cumulative', jsonb_build_array(m.cum_w1, m.cum_w2, m.cum_w3, m.cum_w4),
                      'qtyDiff', m.qty_diff_pct,
                      'deviation', m.deviation_type,
                      'deviationColor', m.deviation_color,
                      'wip', m.wip_qty,
                      'adjust', m.adjust_qty,
                      'factory', m.factory,
                      'hasVolume', m.has_volume
                    ) ORDER BY m.id)
                    FROM mps_effectiveness_material m
                    WHERE m.snapshot_id = t.id
                  ), '[]'::jsonb) AS "materialRows"
                FROM mps_plan_effectiveness t;

                CREATE OR REPLACE VIEW mps_v_period_options AS
                SELECT DISTINCT 'effectiveness'::text AS scope,
                       to_char(period_date, 'YYYY-MM-DD') AS "periodDate",
                       period_label AS "periodLabel"
                FROM mps_plan_effectiveness;
                """);
    }

    private void ensureMpsDatasets() {
        String schema = "";
        Long huaweiId = null;
        if (postgres) {
            schema = jdbc.queryForObject("select current_schema()", String.class);
            if (schema == null || schema.isBlank()) {
                schema = "public";
            }
            List<Long> ids = jdbc.query(
                    "select id from rs_datasource where name = ?",
                    (rs, rowNum) -> rs.getLong(1),
                    "华为云");
            huaweiId = ids.isEmpty() ? null : ids.get(0);
        }
        String q = schema.isEmpty() ? "" : schema + ".";
        String[][] definitions = {
                {"mps_plan_effectiveness",
                        "select * from " + q + "mps_v_plan_effectiveness where entity = :entity and \"periodDate\" = cast(:period as text)"},
                {"mps_period_options",
                        "select scope, \"periodDate\", \"periodLabel\" from " + q + "mps_v_period_options"}
        };
        jdbc.update("""
                delete from rs_dataset
                where name in ('mpsVolatilityAnalysis', 'mpsBalanceAnalysis', 'mpsMultiPeriodTrend',
                               'mpsPlanAdjustRatio', 'mpsPlanEffectiveness', 'mpsReasonEdit')
                """);
        for (String[] definition : definitions) {
            if (postgres) {
                jdbc.update("""
                        insert into rs_dataset(name, datasource_id, sql_text, kind)
                        select ?, ?, ?, 'sql'
                        where not exists (select 1 from rs_dataset where name = ?)
                        """, definition[0], huaweiId, definition[1], definition[0]);
                if (huaweiId != null) {
                    jdbc.update("""
                            update rs_dataset
                               set datasource_id = ?, sql_text = ?
                             where name = ? and datasource_id is null
                            """, huaweiId, definition[1], definition[0]);
                }
            } else {
                jdbc.update("""
                        insert ignore into rs_dataset(name, datasource_id, sql_text, kind)
                        values (?, null, ?, 'sql')
                        """, definition[0], definition[1]);
            }
        }
    }

    private void ensureReportPresentation() {
        if (postgres) {
            addColumn("rs_report", "kind", "varchar(16) not null default 'sheet'");
            addColumn("rs_report", "entry_path", "varchar(256)");
        } else {
            addColumn("rs_report", "kind", "VARCHAR(16) NOT NULL DEFAULT 'sheet'");
            addColumn("rs_report", "entry_path", "VARCHAR(256) NULL");
        }
        String[][] boards = {
                {"运营一致性报表", "/yunying-visual.html?id={id}"},
                {"PR直接释放率", "/material-plan-ops/index.html?tab=pr.html"},
                {"物料预测直接释放率", "/material-plan-ops/index.html?tab=forecast.html"},
                {"叫料计划直接释放率", "/material-plan-ops/index.html?tab=call.html"},
                {"急单数量", "/material-plan-ops/index.html?tab=urgent.html"},
                {"物料计划波动率", "/material-plan-ops/index.html?tab=wave.html"},
                {"物料需求满足率", "/material-plan-ops/index.html?tab=fulfill.html"},
                {"物料承诺达成率", "/material-plan-ops/index.html?tab=commit.html"},
                {"手工RP统计", "/material-plan-ops/index.html?tab=manual-rp.html"},
                {"物料计划准确率", "/material-plan-ops/index.html?tab=mrp-accuracy.html"},
        };
        for (String[] board : boards) {
            jdbc.update("""
                    update rs_report
                    set kind = 'board', entry_path = ?
                    where name = ? and kind = 'sheet' and (entry_path is null or entry_path = '')
                    """, board[1], board[0]);
        }
        jdbc.update("""
                update rs_report
                set kind = 'board'
                where kind = 'sheet'
                  and category_id in (select id from rs_category where name = '主计划报表')
                """);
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

    private void ensureReportParamTable() {
        if (postgres) {
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS rs_report_param (
                      id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                      param_code VARCHAR(64) NOT NULL,
                      param_name VARCHAR(128) NOT NULL,
                      param_value TEXT NULL,
                      created_by VARCHAR(64) NULL,
                      updated_by VARCHAR(64) NULL,
                      created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                      updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                      CONSTRAINT uk_report_param_code UNIQUE (param_code)
                    )
                    """);
            return;
        }
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS rs_report_param (
                  id BIGINT PRIMARY KEY AUTO_INCREMENT,
                  param_code VARCHAR(64) NOT NULL,
                  param_name VARCHAR(128) NOT NULL,
                  param_value TEXT NULL,
                  created_by VARCHAR(64) NULL,
                  updated_by VARCHAR(64) NULL,
                  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  UNIQUE KEY uk_report_param_code (param_code)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
    }

    private void ensureUserTable() {
        if (postgres) {
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS rs_user (
                      id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                      username VARCHAR(64) NOT NULL,
                      password_hash VARCHAR(128) NOT NULL,
                      display_name VARCHAR(64) NOT NULL,
                      enabled BOOLEAN NOT NULL DEFAULT TRUE,
                      created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                      updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                      CONSTRAINT uk_user_username UNIQUE (username)
                    )
                    """);
            return;
        }
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS rs_user (
                  id BIGINT PRIMARY KEY AUTO_INCREMENT,
                  username VARCHAR(64) NOT NULL,
                  password_hash VARCHAR(128) NOT NULL,
                  display_name VARCHAR(64) NOT NULL,
                  enabled TINYINT NOT NULL DEFAULT 1,
                  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  UNIQUE KEY uk_user_username (username)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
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
        for (String table : new String[]{"rs_report", "rs_dataset", "rs_datasource", "rs_user", "rs_report_param"}) {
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
        String schemaPredicate = postgres ? "table_schema = current_schema()" : "table_schema = database()";
        Number count = jdbc.queryForObject("""
                select count(*) from information_schema.columns
                where %s and table_name = ? and column_name = ?
                """.formatted(schemaPredicate), Number.class, table, column);
        if (count == null || count.longValue() == 0) {
            jdbc.execute("alter table " + table + " add column " + column + " " + definition);
        }
    }
}
