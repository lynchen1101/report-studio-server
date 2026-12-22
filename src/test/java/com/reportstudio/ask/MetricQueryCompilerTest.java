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
}
