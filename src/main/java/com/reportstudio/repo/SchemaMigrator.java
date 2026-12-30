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
                {"doc-ask-sql", "探索 SQL 确认", "探索查询,SQL确认",
                        "语义层未覆盖的问题会先生成只读 SQL。页面展示 SQL 后，需要确认才会真正查询。已发布指标仍按认证口径直接查询。"},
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
        ensureMpsQuietly("视图", this::ensureMpsViews);
        ensureMpsQuietly("函数", this::ensureMpsReasonEditFunction);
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
                CREATE OR REPLACE VIEW mps_v_volatility_analysis AS
                SELECT
                  a.id,
                  a.entity,
                  to_char(a.period_date, 'YYYY-MM-DD') AS "periodDate",
                  a.period_label AS "periodLabel",
                  to_char(a.updated_at, 'YYYY-MM-DD HH24:MI:SS') AS "updatedAt",
                  a.data_source AS "dataSource",
                  CASE WHEN a.generated_at IS NULL THEN NULL
                       ELSE to_char(a.generated_at, 'YYYY-MM-DD HH24:MI:SS') END AS "generatedAt",
                  a.kpi,
                  a.distribution_total AS "distributionTotal",
                  a.distribution,
                  a.product_lines AS "productLines",
                  COALESCE((
                    SELECT jsonb_agg(jsonb_build_object(
                      'productLine', g.product_line,
                      'enteredProjects', g.entered_projects,
                      'materialCount', g.material_count,
                      'highVolCount', g.high_vol_count,
                      'totalImpact', g.total_impact,
                      'allListed', g.all_listed,
                      'top5Impact', g.top5_impact,
                      'projects', COALESCE((
                        SELECT jsonb_agg(jsonb_build_object(
                          'id', p.id,
                          'code', p.project_code,
                          'productLine', p.product_line,
                          'planner', p.planner,
                          'highVolMaterials', p.high_vol_materials,
                          'materialCount', p.material_count,
                          'weeks', jsonb_build_array(
                            jsonb_build_object('current', p.w1_current, 'previous', p.w1_previous),
                            jsonb_build_object('current', p.w2_current, 'previous', p.w2_previous),
                            jsonb_build_object('current', p.w3_current, 'previous', p.w3_previous)
                          ),
                          'currentTotal', p.current_total,
                          'previousTotal', p.previous_total,
                          'weightedVolatility', p.weighted_volatility,
                          'impact', p.impact,
                          'calcVolRatio', p.calc_vol_ratio,
                          'keyMaterial', p.key_material,
                          'reason', COALESCE(pe.reason, p.reason),
                          'reasonAuthor', COALESCE(pe.edited_by, p.reason_author),
                          'reasonAt', to_char(COALESCE(pe.edited_at, p.reason_at), 'YYYY-MM-DD HH24:MI:SS')
                        ) ORDER BY p.rank_no, p.id)
                        FROM mps_volatility_top_project p
                        LEFT JOIN mps_reason_edit pe
                          ON pe.scope_type = 'project' AND pe.entity = a.entity
                         AND pe.period_date = a.period_date AND pe.target_code = p.project_code
                        WHERE p.snapshot_id = a.id AND p.product_line = g.product_line
                      ), '[]'::jsonb)
                    ) ORDER BY g.sort_no, g.id)
                    FROM mps_volatility_top_group g
                    WHERE g.snapshot_id = a.id
                  ), '[]'::jsonb) AS "topGroups",
                  COALESCE((
                    SELECT jsonb_agg(jsonb_build_object(
                      'id', d.id,
                      'code', d.code,
                      'name', d.material_name,
                      'version', d.version_label,
                      'productLine', d.product_line,
                      'projectCode', d.project_code,
                      'planner', d.planner,
                      'current', jsonb_build_array(d.w1_current, d.w2_current, d.w3_current, d.w4_current),
                      'previous', jsonb_build_array(d.w1_previous, d.w2_previous, d.w3_previous, d.w4_previous),
                      'totalCurrent', d.total_current,
                      'totalPrevious', d.total_previous,
                      'volatility', d.volatility,
                      'impact', d.impact,
                      'calcVolRatio', d.calc_vol_ratio,
                      'calcGap', d.calc_gap,
                      'reason', COALESCE(de.reason, d.reason),
                      'reasonAuthor', COALESCE(de.edited_by, d.reason_author),
                      'reasonAt', to_char(COALESCE(de.edited_at, d.reason_at), 'YYYY-MM-DD HH24:MI:SS'),
                      'note', COALESCE(de.note, d.note),
                      'highVol', d.high_vol
                    ) ORDER BY d.id)
                    FROM mps_volatility_detail d
                    LEFT JOIN mps_reason_edit de
                      ON de.scope_type = 'material' AND de.entity = a.entity
                     AND de.period_date = a.period_date AND de.target_code = d.code
                    WHERE d.snapshot_id = a.id
                  ), '[]'::jsonb) AS "detailRows"
                FROM mps_volatility_analysis a;

                CREATE OR REPLACE VIEW mps_v_balance_analysis AS
                SELECT
                  a.id,
                  a.entity,
                  to_char(a.period_date, 'YYYY-MM-DD') AS "periodDate",
                  a.period_label AS "periodLabel",
                  to_char(a.updated_at, 'YYYY-MM-DD HH24:MI:SS') AS "updatedAt",
                  a.kpi,
                  a.weekly_distribution AS "weeklyDistribution",
                  a.monthly_table AS "monthlyTable",
                  a.monthly_total AS "monthlyTotal",
                  a.rating_distribution AS "ratingDistribution",
                  COALESCE((
                    SELECT jsonb_agg(jsonb_build_object(
                      'project', p.project_code,
                      'planner', p.planner,
                      'codeCount', p.code_count,
                      'total4w', p.total_4w,
                      'weeks', jsonb_build_array(p.w1, p.w2, p.w3, p.w4),
                      'peakShare', p.peak_share,
                      'peakRatio', p.peak_ratio,
                      'emptyWeeks', p.empty_weeks,
                      'balanceRate', p.balance_rate,
                      'grade', p.grade
                    ) ORDER BY p.total_4w DESC, p.id)
                    FROM mps_balance_project p
                    WHERE p.snapshot_id = a.id
                  ), '[]'::jsonb) AS "projectRows"
                FROM mps_balance_analysis a;

                CREATE OR REPLACE VIEW mps_v_multi_period_trend AS
                SELECT
                  t.id,
                  t.entity,
                  to_char(t.range_start_date, 'YYYY-MM-DD') AS "rangeStartDate",
                  to_char(t.range_end_date, 'YYYY-MM-DD') AS "rangeEndDate",
                  t.range_start_label AS "rangeStartLabel",
                  t.range_end_label AS "rangeEndLabel",
                  to_char(t.updated_at, 'YYYY-MM-DD HH24:MI:SS') AS "updatedAt",
                  t.kpi,
                  t.periods,
                  t.period_labels AS "periodLabels",
                  t.volatility_trend AS "volatilityTrend",
                  COALESCE((
                    SELECT jsonb_agg(jsonb_build_object(
                      'period', to_char(v.period_date, 'YYYY-MM-DD'),
                      'materials', v.materials,
                      'total3w', v.total_3w,
                      'allVol', v.all_vol,
                      'allDiff', v.all_diff,
                      'cpVol', v.cp_vol,
                      'cpDiff', v.cp_diff,
                      'under10', v.under10_ratio,
                      'ge90', v.ge90_count
                    ) ORDER BY v.period_date, v.id)
                    FROM mps_trend_period_metric v
                    WHERE v.snapshot_id = t.id
                  ), '[]'::jsonb) AS "volatilityDetail",
                  t.distribution_periods AS "distributionPeriods",
                  t.distribution_weeks AS "distributionWeeks",
                  t.balance_trend AS "balanceTrend",
                  COALESCE((
                    SELECT jsonb_agg(jsonb_build_object(
                      'period', to_char(b.period_date, 'YYYY-MM-DD'),
                      'range', b.week_range,
                      'total4w', b.total_4w,
                      'allBalance', b.all_balance,
                      'cpBalance', b.cp_balance,
                      'peakRatio', b.cp_peak_ratio,
                      'cpWeighted', b.cp_weighted,
                      'cpQualified', b.cp_qualified
                    ) ORDER BY b.period_date, b.id)
                    FROM mps_trend_balance_metric b
                    WHERE b.snapshot_id = t.id
                  ), '[]'::jsonb) AS "balanceDetail",
                  t.product_line_series AS "productLineSeries",
                  COALESCE((
                    SELECT jsonb_agg(jsonb_build_object(
                      'period', to_char(f.period_date, 'YYYY-MM-DD'),
                      'added', f.added,
                      'count', f.row_count,
                      'share', f.share,
                      'topPlanner', f.top_planner,
                      'maxSingle', f.max_single
                    ) ORDER BY f.period_date, f.id)
                    FROM mps_trend_first_month f
                    WHERE f.snapshot_id = t.id
                  ), '[]'::jsonb) AS "firstMonthRows",
                  COALESCE((
                    SELECT jsonb_agg(jsonb_build_object('planner', pm.planner, 'values', pm.values) ORDER BY pm.min_id)
                    FROM (
                      SELECT m.planner, min(m.id) AS min_id,
                        (SELECT jsonb_agg(COALESCE(to_jsonb(cell.added), 'null'::jsonb) ORDER BY ord)
                           FROM jsonb_array_elements_text(t.periods) WITH ORDINALITY AS e(period, ord)
                           LEFT JOIN mps_trend_planner_matrix cell
                             ON cell.snapshot_id = t.id AND cell.planner = m.planner
                            AND to_char(cell.period_date, 'YYYY-MM-DD') = e.period
                        ) AS values
                      FROM mps_trend_planner_matrix m
                      WHERE m.snapshot_id = t.id
                      GROUP BY m.planner
                    ) pm
                  ), '[]'::jsonb) AS "plannerMatrix",
                  COALESCE((
                    SELECT jsonb_agg(jsonb_build_object(
                      'project', pc.project_code,
                      'values', pc.values,
                      'total', pc.total_contribution
                    ) ORDER BY pc.min_id)
                    FROM (
                      SELECT c.project_code, min(c.id) AS min_id, max(c.total_contribution) AS total_contribution,
                        (SELECT jsonb_agg(COALESCE(to_jsonb(cell.contribution), 'null'::jsonb) ORDER BY ord)
                           FROM jsonb_array_elements_text(t.periods) WITH ORDINALITY AS e(period, ord)
                           LEFT JOIN mps_trend_project_contribution cell
                             ON cell.snapshot_id = t.id AND cell.project_code = c.project_code
                            AND to_char(cell.period_date, 'YYYY-MM-DD') = e.period
                        ) AS values
                      FROM mps_trend_project_contribution c
                      WHERE c.snapshot_id = t.id
                      GROUP BY c.project_code
                    ) pc
                  ), '[]'::jsonb) AS "projectContributions"
                FROM mps_multi_period_trend t;

                CREATE OR REPLACE VIEW mps_v_plan_adjust_ratio AS
                SELECT
                  a.id,
                  a.entity,
                  to_char(a.period_date, 'YYYY-MM-DD') AS "periodDate",
                  a.period_label AS "periodLabel",
                  to_char(a.updated_at, 'YYYY-MM-DD HH24:MI:SS') AS "updatedAt",
                  a.kpi,
                  a.trend,
                  a.inconsistency,
                  COALESCE((
                    SELECT jsonb_agg(jsonb_build_object(
                      'name', l.product_line,
                      'total', l.total_sku,
                      'adjusted', l.adjusted_sku,
                      'ratio', l.adjust_ratio
                    ) ORDER BY l.sort_no, l.id)
                    FROM mps_adjust_line_summary l
                    WHERE l.snapshot_id = a.id
                  ), '[]'::jsonb) AS "lineSummary",
                  COALESCE((
                    SELECT jsonb_agg(jsonb_build_object(
                      'project', p.project_code,
                      'planner', p.planner_text,
                      'total', p.total_sku,
                      'adjusted', p.adjusted_sku,
                      'ratio', p.adjust_ratio
                    ) ORDER BY p.adjusted_sku DESC, p.id)
                    FROM mps_adjust_project_summary p
                    WHERE p.snapshot_id = a.id
                  ), '[]'::jsonb) AS "projectSummary",
                  a.cross_summary AS "crossSummary",
                  COALESCE((
                    SELECT jsonb_agg(jsonb_build_object(
                      'id', m.id,
                      'code', m.material_code,
                      'desc', m.material_desc,
                      'project', m.project_code,
                      'factories', m.factory_codes,
                      'increase', m.increase_qty,
                      'decrease', m.decrease_qty
                    ) ORDER BY m.increase_qty DESC, m.id)
                    FROM mps_cross_factory_material m
                    WHERE m.snapshot_id = a.id
                  ), '[]'::jsonb) AS "crossMaterials",
                  COALESCE((
                    SELECT jsonb_agg(jsonb_build_object(
                      'id', d.id,
                      'code', d.material_code,
                      'factoryCode', d.factory_code,
                      'factoryName', d.factory_name,
                      'desc', d.material_desc,
                      'project', d.project_code,
                      'previous', d.previous_qty,
                      'current', d.current_qty,
                      'change', d.change_qty,
                      'direction', d.direction
                    ) ORDER BY d.id)
                    FROM mps_cross_factory_detail d
                    WHERE d.snapshot_id = a.id
                  ), '[]'::jsonb) AS "crossDetails",
                  COALESCE((
                    SELECT jsonb_agg(jsonb_build_object(
                      'id', s.id,
                      'code', s.sku_code,
                      'factory', s.factory_code,
                      'factoryName', s.factory_name,
                      'desc', s.material_desc,
                      'project', s.project_code,
                      'productLine', s.product_line,
                      'planner', s.planner,
                      'changedDays', s.changed_days,
                      'suggested', s.suggested_qty,
                      'adjusted', s.adjusted_qty,
                      'diff', s.diff_qty,
                      'involved', s.involved_qty
                    ) ORDER BY s.involved_qty DESC, s.id)
                    FROM mps_adjusted_sku s
                    WHERE s.snapshot_id = a.id
                  ), '[]'::jsonb) AS "skuRows"
                FROM mps_plan_adjust_ratio a;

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
                SELECT DISTINCT scope, "periodDate", "periodLabel"
                FROM (
                  SELECT 'analysis'::text AS scope,
                         to_char(period_date, 'YYYY-MM-DD') AS "periodDate",
                         period_label AS "periodLabel"
                  FROM mps_volatility_analysis
                  UNION
                  SELECT 'analysis'::text,
                         to_char(period_date, 'YYYY-MM-DD'),
                         period_label
                  FROM mps_balance_analysis
                  UNION
                  SELECT 'analysis'::text,
                         to_char(period_date, 'YYYY-MM-DD'),
                         period_label
                  FROM mps_plan_adjust_ratio
                  UNION
                  SELECT 'effectiveness'::text,
                         to_char(period_date, 'YYYY-MM-DD'),
                         period_label
                  FROM mps_plan_effectiveness
                  UNION
                  SELECT 'trend'::text, p::text, p::text
                  FROM mps_multi_period_trend t,
                       jsonb_array_elements_text(t.periods) AS p
                ) options;
                """);
    }

    private void ensureMpsReasonEditFunction() {
        jdbc.execute("""
                CREATE OR REPLACE FUNCTION mps_reason_edit_dispatch(
                  p_action text,
                  p_scope_type text,
                  p_entity text,
                  p_period date,
                  p_target_code text,
                  p_reason text,
                  p_note text,
                  p_editor text
                ) RETURNS jsonb
                LANGUAGE plpgsql
                AS $$
                DECLARE
                  v_action text := lower(coalesce(trim(p_action), ''));
                  v_scope text := nullif(trim(p_scope_type), '');
                  v_entity text := nullif(trim(p_entity), '');
                  v_editor text;
                  v_result jsonb;
                BEGIN
                  IF v_entity IS NULL OR v_entity NOT IN ('cp', 'all') THEN
                    RAISE EXCEPTION '参数 entity 只能为 cp 或 all';
                  END IF;
                  IF p_period IS NULL THEN
                    RAISE EXCEPTION '参数 period 不能为空';
                  END IF;
                  IF (v_action = 'save' OR v_action = 'delete') THEN
                    IF v_scope IS NULL OR v_scope NOT IN ('material', 'project') THEN
                      RAISE EXCEPTION '参数 scopeType 只能为 material 或 project';
                    END IF;
                  ELSIF v_scope IS NOT NULL AND v_scope NOT IN ('material', 'project') THEN
                    RAISE EXCEPTION '参数 scopeType 只能为 material 或 project';
                  END IF;

                  IF v_action = 'save' THEN
                    IF p_target_code IS NULL OR trim(p_target_code) = '' THEN
                      RAISE EXCEPTION '参数 targetCode 不能为空';
                    END IF;
                    IF length(trim(p_target_code)) > 64 THEN
                      RAISE EXCEPTION 'targetCode 不能超过 64 个字符';
                    END IF;
                    IF p_reason IS NOT NULL AND length(p_reason) > 255 THEN
                      RAISE EXCEPTION '原因分析不能超过 255 个字符';
                    END IF;
                    v_editor := coalesce(nullif(trim(p_editor), ''), '未署名');
                    IF length(v_editor) > 64 THEN
                      RAISE EXCEPTION '编辑人不能超过 64 个字符';
                    END IF;
                    INSERT INTO mps_reason_edit(scope_type, entity, period_date, target_code, reason, note, edited_by, edited_at)
                    VALUES (v_scope, v_entity, p_period, trim(p_target_code),
                            nullif(trim(p_reason), ''), p_note, v_editor, current_timestamp)
                    ON CONFLICT (scope_type, entity, period_date, target_code)
                    DO UPDATE SET reason = EXCLUDED.reason,
                                  note = EXCLUDED.note,
                                  edited_by = EXCLUDED.edited_by,
                                  edited_at = current_timestamp;
                    RETURN jsonb_build_object('message', '已保存');
                  ELSIF v_action = 'delete' THEN
                    IF p_target_code IS NULL OR trim(p_target_code) = '' THEN
                      RAISE EXCEPTION '参数 targetCode 不能为空';
                    END IF;
                    DELETE FROM mps_reason_edit
                    WHERE scope_type = v_scope
                      AND entity = v_entity
                      AND period_date = p_period
                      AND target_code = trim(p_target_code);
                    IF NOT FOUND THEN
                      RETURN jsonb_build_object('message', '未找到对应的人工编辑记录');
                    END IF;
                    RETURN jsonb_build_object('message', '已删除');
                  ELSE
                    SELECT coalesce(jsonb_agg(jsonb_build_object(
                      'scopeType', r.scope_type,
                      'entity', r.entity,
                      'periodDate', to_char(r.period_date, 'YYYY-MM-DD'),
                      'targetCode', r.target_code,
                      'reason', r.reason,
                      'note', r.note,
                      'editedBy', r.edited_by,
                      'editedAt', to_char(r.edited_at, 'YYYY-MM-DD HH24:MI:SS')
                    ) ORDER BY r.edited_at DESC, r.target_code ASC), '[]'::jsonb)
                    INTO v_result
                    FROM mps_reason_edit r
                    WHERE r.entity = v_entity
                      AND r.period_date = p_period
                      AND (v_scope IS NULL OR r.scope_type = v_scope);
                    RETURN v_result;
                  END IF;
                END;
                $$;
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
                {"mps_volatility_analysis",
                        "select * from " + q + "mps_v_volatility_analysis where entity = :entity and \"periodDate\" = cast(:period as text)"},
                {"mps_balance_analysis",
                        "select * from " + q + "mps_v_balance_analysis where entity = :entity and \"periodDate\" = cast(:period as text)"},
                {"mps_multi_period_trend",
                        "select * from " + q + "mps_v_multi_period_trend where entity = :entity and \"rangeStartDate\" = cast(:start as text) and \"rangeEndDate\" = cast(:end as text)"},
                {"mps_plan_adjust_ratio",
                        "select * from " + q + "mps_v_plan_adjust_ratio where entity = :entity and \"periodDate\" = cast(:period as text)"},
                {"mps_plan_effectiveness",
                        "select * from " + q + "mps_v_plan_effectiveness where entity = :entity and \"periodDate\" = cast(:period as text)"},
                {"mps_reason_edit",
                        "select " + q + "mps_reason_edit_dispatch(cast(:action as text), cast(:scopeType as text), cast(:entity as text), "
                                + "cast(coalesce(:periodDate, :period) as date), cast(:targetCode as text), "
                                + "cast(:reason as text), cast(:note as text), cast(:editedBy as text)) as result"},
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
        for (String table : new String[]{"rs_report", "rs_dataset", "rs_datasource", "rs_user"}) {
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
