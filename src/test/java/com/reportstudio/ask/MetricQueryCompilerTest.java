package com.reportstudio.ask;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.reportstudio.sql.SqlGuard;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MetricQueryCompilerTest {
    private final SemanticCatalog catalog = new SemanticCatalog(new ObjectMapper());
    private final AskIntentParser parser = new AskIntentParser(catalog);
    private final MetricQueryCompiler compiler = new MetricQueryCompiler(catalog);

    @Test
    void accuracySqlIsReadOnlyAndUsesCertifiedFormula() {
        AskIntent intent = parser.parse("本期物料计划准确率是多少？");
        CompiledQuery query = compiler.compile(intent, "w-20261207");
        String checked = SqlGuard.validate(query.sql());
        assertTrue(checked.toLowerCase().contains("mrp_plan"));
        assertTrue(checked.contains("accuracy_rate"));
        assertTrue(!checked.contains("as dim"));
        assertEquals("DUN-DAY", query.params().get("figure_code"));
    }

    @Test
    void accuracyRejectsUnsupportedWeekFigure() {
        AskIntent week = parser.parse("DUN-WEEK 各一级品类准确率");
        assertEquals("mrp_accuracy", week.metricId());
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> compiler.compile(week, "w-20261207"));
        assertTrue(error.getMessage().contains("DUN-DAY"));
        assertTrue(error.getMessage().contains("DUN-TIME"));
        assertTrue(error.getMessage().contains("不支持 DUN-WEEK"));

        CompiledQuery time = compiler.compile(parser.parse("DUN-TIME 各一级品类准确率"), "w-20261207");
        assertEquals("DUN-TIME", time.params().get("figure_code"));
    }

    @Test
    void prReleaseSqlUsesCertifiedTable() {
        AskIntent intent = parser.parse("本期采购申请释放率是多少？");
        CompiledQuery query = compiler.compile(intent, "W-20261214");
        String checked = SqlGuard.validate(query.sql());
        assertTrue(checked.contains("mrp_business_pr_release_rate"));
        assertTrue(checked.contains("release_pr_cnt"));
    }

    @Test
    void planningSqlDropsTotalRows() {
        AskIntent intent = parser.parse("各计划类型的 W1 需求");
        CompiledQuery query = compiler.compile(intent, "W-20261207");
        SqlGuard.validate(query.sql());
        assertTrue(query.sql().contains("合计"));
        assertTrue(query.sql().contains("bk_qty_001"));
    }

    @Test
    void compileSqlTemplateOverridesJavaBranch() {
        var definition = catalog.root().path("metrics").get(0).deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) definition).put("id", "custom_metric");
        ((com.fasterxml.jackson.databind.node.ObjectNode) definition).put("compileSql",
                "select count(*) as row_count from themetis_data.stg_sales_order where tenant_id = cast(:tenant_id as bigint)");
        SemanticCatalog.Metric metric = SemanticCatalog.readMetric(definition);
        SemanticCatalog view = catalog.overlay(metric);
        MetricQueryCompiler templated = new MetricQueryCompiler(view);
        AskIntent intent = new AskIntent("自定义指标", "custom_metric", null, true, "MRP_PLAN", null, null, 50,
                "2026-10-01", "2026-12-09", null);
        CompiledQuery query = templated.compile(intent, null);
        SqlGuard.validate(query.sql());
        assertTrue(query.sql().contains("stg_sales_order"));
        assertTrue(query.sql().contains("row_count"));
    }

    @Test
    void urgentSqlReadsTheCurrentPlanningDetailSourceDirectly() {
        AskIntent intent = parser.parse("本月紧急计划数量是多少？");
        assertEquals("urgent_qty", intent.metricId());
        CompiledQuery query = compiler.compile(intent, null);
        String checked = SqlGuard.validateForAsk(query.sql());
        assertTrue(checked.contains("themetis_data.scp_jit_planning_details_current_out"));
        assertTrue(checked.contains("count(distinct planner)"));
        assertTrue(checked.contains("pickupname"));
        assertFalse(checked.contains("themetis_report.mpo_urgent_qty"));
        assertEquals("12月", query.params().get("month_label"));
        assertEquals("2026-12-01", query.params().get("start_date"));
        assertEquals("2026-12-31", query.params().get("end_date"));
    }

    @Test
    void mpsBalanceSqlUsesTheMigratedDataSchema() {
        AskIntent intent = parser.parse("本期MPS供需平衡怎么样？");
        assertEquals("mps_balance", intent.metricId());
        CompiledQuery query = compiler.compile(intent, null);
        String checked = SqlGuard.validateForAsk(query.sql());
        assertTrue(checked.contains("themetis_data.mps_operation_balance_project"));
        assertFalse(checked.contains("themetis_report.mps_operation_balance_project"));
        assertTrue(compiler.latestPeriodSql("mps_balance")
                .contains("themetis_data.mps_operation_balance_project"));
    }
}
