package com.reportstudio.ask;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.reportstudio.sql.SqlGuard;
import org.junit.jupiter.api.Test;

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
}
