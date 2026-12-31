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
            ensureSemanticTables();
            ensureAskTables();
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
        ensureSemanticTables();
        ensureAskTables();
        linkDatasetsAlreadyUsed();
    }

    private void ensureSemanticTables() {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS rs_semantic_metric (
                  id VARCHAR(64) PRIMARY KEY,
                  title VARCHAR(128) NOT NULL,
                  domain VARCHAR(64) NOT NULL,
                  status VARCHAR(16) NOT NULL,
                  certified BOOLEAN NOT NULL DEFAULT FALSE,
                  published_version VARCHAR(32) NULL,
                  ever_published BOOLEAN NOT NULL DEFAULT FALSE,
                  updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS rs_semantic_metric_draft (
                  metric_id VARCHAR(64) PRIMARY KEY,
                  definition_json TEXT NOT NULL,
                  updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS rs_semantic_release (
                  version VARCHAR(32) PRIMARY KEY,
                  summary VARCHAR(512) NOT NULL,
                  publisher VARCHAR(64) NOT NULL,
                  glossary_json TEXT NOT NULL,
                  metadata_json TEXT NULL,
                  published_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  current_flag BOOLEAN NOT NULL DEFAULT FALSE
                )
                """);
        try {
            jdbc.execute("ALTER TABLE rs_semantic_release ADD COLUMN IF NOT EXISTS metadata_json TEXT");
        } catch (Exception ignored) {
            // 旧库补列失败时，后续读写会回退到默认元数据。
        }
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS rs_semantic_release_item (
                  version VARCHAR(32) NOT NULL,
                  metric_id VARCHAR(64) NOT NULL,
                  definition_json TEXT NOT NULL,
                  PRIMARY KEY (version, metric_id)
                )
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS rs_semantic_example (
                  metric_id VARCHAR(64) NOT NULL,
                  example_id VARCHAR(128) NOT NULL,
                  question VARCHAR(512) NOT NULL,
                  semantic_query_json TEXT NOT NULL,
                  PRIMARY KEY (metric_id, example_id)
                )
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS rs_semantic_glossary (
                  id VARCHAR(32) PRIMARY KEY,
                  glossary_json TEXT NOT NULL,
                  updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS rs_llm_config (
                  id INT PRIMARY KEY,
                  base_url VARCHAR(512) NOT NULL,
                  api_key_enc TEXT NOT NULL,
                  model VARCHAR(128) NOT NULL,
                  updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """);
    }

    private void ensureAskTables() {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS rs_ask_conversation (
                  id VARCHAR(32) PRIMARY KEY,
                  title VARCHAR(200) NOT NULL,
                  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS rs_ask_message (
                  id VARCHAR(32) PRIMARY KEY,
                  conversation_id VARCHAR(32) NOT NULL,
                  role VARCHAR(16) NOT NULL,
                  text TEXT NOT NULL,
                  answer_json TEXT,
                  pending_question VARCHAR(200),
                  error VARCHAR(64),
                  feedback VARCHAR(16),
                  feedback_note TEXT,
                  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS rs_ask_favorite (
                  id VARCHAR(32) PRIMARY KEY,
                  question VARCHAR(200) NOT NULL,
                  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS rs_ask_eval_case (
                  id VARCHAR(64) PRIMARY KEY,
                  question VARCHAR(200) NOT NULL,
                  expect_metric_id VARCHAR(64),
                  enabled BOOLEAN NOT NULL DEFAULT TRUE
                )
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS rs_ask_eval_run (
                  id VARCHAR(32) PRIMARY KEY,
                  started_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  finished_at TIMESTAMP,
                  total INT NOT NULL DEFAULT 0,
                  passed INT NOT NULL DEFAULT 0,
                  detail_json TEXT
                )
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS rs_ask_document (
                  id VARCHAR(32) PRIMARY KEY,
                  title VARCHAR(200) NOT NULL,
                  tags VARCHAR(200),
                  content TEXT NOT NULL,
                  enabled BOOLEAN NOT NULL DEFAULT TRUE,
                  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """);
        String[][] seeds = {
                {"doc-w1-w9", "W1-W9 与 M1-M6", "计划桶,W1-W9,M1-M6",
                        "W1-W9 是周计划桶，M1-M6 是月计划桶。两套口径不能相加。问计划需求时要先确认看周桶还是月桶。"},
                {"doc-kitting", "齐套运营看板指标口径", "任务令,齐套率,时欠,欠齐套率,齐套运营看板,缺料量,工单量",
                        "齐套运营看板的数据源为 themetis_erp.erp_production_order 和 erp_production_order_component。"
                                + "工单量 = sum(product_quantity)。每个工单先取有效物料行 min(issued_quantity / required_quantity)，"
                                + "比例限制在 0 到 1，required_quantity <= 0 按已满足处理；"
                                + "单工单缺料量 = (1 - 该比例) * product_quantity，总缺料量 = sum(单工单缺料量)。"
                                + "数量加权齐套率 = sum(该比例 * product_quantity) / sum(product_quantity)。"
                                + "任务令时欠齐套率 = 缺料量 / 工单量 = 1 - 数量加权齐套率。"},
                {"doc-unfinished-open", "未完工工单份数", "未完工工单分析看板,未完工工单份数,工单数,统计口径,怎么计算",
                        "未完工工单份数 = themetis_erp.erp_production_order 中 order_status <> 'COMPLETED' 的工单记录数，即 count(*)。"
                                + "筛选时先按 planned_end_date 所在日期范围过滤，再可按 supply_unit_code（工厂）、"
                                + "production_order_type（工单类型）等条件过滤。它不是 product_quantity 求和；"
                                + "completed_quantity = 0 只用于单独统计“过期未开工”，不是未完工工单的判定条件。"},
                {"doc-process-unfinished", "未完工工单分析看板指标口径", "未完工工单分析看板,过期工单数,过期未开工,本周未完工,覆盖工厂数,过期时长,工单明细",
                        "数据源：themetis_erp.erp_production_order、themetis_erp.erp_production_order_component。"
                                + "未完工口径是 order_status <> 'COMPLETED'，开始/结束日期按 planned_end_date 筛选。"
                                + "未完工工单份数 = 未完工工单记录数；过期工单数 = 未完工且 planned_end_date < 当前时间；"
                                + "过期未开工 = 过期且 completed_quantity = 0；本周未完工 = 未完工且 planned_end_date 在当前周（周一至周日）；"
                                + "覆盖工厂数 = 未完工工单的 distinct supply_unit_code 数量。"
                                + "过期时长 = 当前日期 - planned_end_date，分 1-7、8-14、15-30、31-90、90天以上。"
                                + "工单明细按 supply_unit_code 展示：未完工、已过期、部分完工（未完工且 completed_quantity > 0）、"
                                + "已投料（有效物料行 issued_quantity 合计 > 0）、未投料（有效物料行 issued_quantity 合计 = 0）。"
                                + "本周、W1（下周）、W2（下下周）按 planned_end_date 所属周次，分别统计部分完工、已投料、未投料数量。"},
                {"doc-process-wip", "在制工单执行监控看板指标口径", "在制工单执行监控,在制工单条目数,制造数量合计,开工过期,完工过期,未到期数",
                        "数据源：themetis_erp.erp_production_order、themetis_erp.erp_production_order_component。"
                                + "在制工单条目数 = count(*)；制造数量合计 = sum(product_quantity)。"
                                + "日均计划产出 = product_quantity / (计划完工日期 - 计划开工日期 + 1)。"
                                + "开工过期：计划开工次日至计划完工当日，累计产出低于截至观察日应完成量时，"
                                + "延期天数 = ceil(差异数量 / 日均计划产出)。"
                                + "完工过期：超过计划完工日期且 completed_quantity < product_quantity 时，"
                                + "延期天数 = ceil(未完成数量 / 日均计划产出)。"
                                + "未到期数：在计划期间内完成的数量。工单执行矩阵按工厂、项目展示延期分档和未到期数。"}
        };
        for (String[] doc : seeds) {
            Integer count = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM rs_ask_document WHERE id = ?", Integer.class, doc[0]);
            if (count == null || count == 0) {
                jdbc.update("""
                        INSERT INTO rs_ask_document (id, title, tags, content, enabled)
                        VALUES (?, ?, ?, ?, TRUE)
                        """, doc[0], doc[1], doc[2], doc[3]);
            }
        }
        jdbc.update("""
                UPDATE rs_ask_document
                   SET title = ?, tags = ?, content = ?, updated_at = CURRENT_TIMESTAMP
                 WHERE id = 'doc-kitting'
                   AND content LIKE '任务令时欠齐套率目前没有%'
                """, "齐套运营看板指标口径", "任务令,齐套率,时欠,欠齐套率,齐套运营看板,缺料量,工单量",
                "齐套运营看板的数据源为 themetis_erp.erp_production_order 和 erp_production_order_component。"
                        + "工单量 = sum(product_quantity)。每个工单先取有效物料行 min(issued_quantity / required_quantity)，"
                        + "比例限制在 0 到 1，required_quantity <= 0 按已满足处理；"
                        + "单工单缺料量 = (1 - 该比例) * product_quantity，总缺料量 = sum(单工单缺料量)。"
                        + "数量加权齐套率 = sum(该比例 * product_quantity) / sum(product_quantity)。"
                        + "任务令时欠齐套率 = 缺料量 / 工单量 = 1 - 数量加权齐套率。");
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS rs_ask_retrieve_doc (
                  id VARCHAR(64) PRIMARY KEY,
                  datasource_id BIGINT NOT NULL,
                  kind VARCHAR(16) NOT NULL,
                  ref_key VARCHAR(256) NOT NULL,
                  title TEXT,
                  body TEXT,
                  extra_json TEXT,
                  updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  UNIQUE (datasource_id, kind, ref_key)
                )
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS rs_ask_sql_example (
                  id VARCHAR(32) PRIMARY KEY,
                  datasource_id BIGINT NOT NULL,
                  tenant_id VARCHAR(64),
                   question TEXT NOT NULL,
                   sql_text TEXT NOT NULL,
                   schema_name VARCHAR(128),
                   table_name VARCHAR(128),
                   reviewed BOOLEAN NOT NULL DEFAULT FALSE,
                   created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                 )
                 """);
        ensureSqlExampleReviewColumn();
    }

    private void ensureSqlExampleReviewColumn() {
        if (postgres) {
            try {
                jdbc.execute("ALTER TABLE rs_ask_sql_example ADD COLUMN IF NOT EXISTS reviewed BOOLEAN NOT NULL DEFAULT TRUE");
                jdbc.execute("ALTER TABLE rs_ask_sql_example ALTER COLUMN reviewed SET DEFAULT FALSE");
            } catch (RuntimeException ex) {
                LOG.warn("补齐 SQL 样例审核字段失败：{}", ex.getMessage());
            }
            return;
        }
        try {
            jdbc.execute("ALTER TABLE rs_ask_sql_example ADD COLUMN reviewed BOOLEAN NOT NULL DEFAULT TRUE");
        } catch (RuntimeException ignored) {
            // Column already exists.
        }
        try {
            jdbc.execute("ALTER TABLE rs_ask_sql_example MODIFY COLUMN reviewed BOOLEAN NOT NULL DEFAULT FALSE");
        } catch (RuntimeException ex) {
            LOG.warn("设置 SQL 样例审核字段默认值失败：{}", ex.getMessage());
        }
    }

    private void ensureMpsObjects() {
        ensureMpsQuietly("数据集", this::ensureMpsDatasets);
    }

    private void ensureMpsQuietly(String name, Runnable action) {
        try {
            action.run();
        } catch (Exception ex) {
            LOG.warn("MPS {}初始化失败，已跳过，不影响主服务启动：{}", name, ex.getMessage());
        }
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
        String[][] definitions = {};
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
