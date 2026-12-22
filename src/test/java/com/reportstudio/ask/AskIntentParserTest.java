package com.reportstudio.ask;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AskIntentParserTest {
    private final SemanticCatalog catalog = new SemanticCatalog(new ObjectMapper());
    private final AskIntentParser parser = new AskIntentParser(catalog);

    @Test
    void mapsAccuracyQuestion() {
        AskIntent intent = parser.parse("本期物料计划准确率是多少？");
        assertEquals("mrp_accuracy", intent.metricId());
        assertTrue(intent.latestPeriod());
        assertEquals("DUN-WEEK", intent.figureCode());
    }

    @Test
    void mapsPlanningDemandAndPeriod() {
        AskIntent intent = parser.parse("W-20261207 各计划类型的 W1 需求");
        assertEquals("planning_demand", intent.metricId());
        assertEquals("W-20261207", intent.period());
        assertEquals("planning_type", intent.groupBy());
    }

    @Test
    void prefersAvailableInventory() {
        AskIntent intent = parser.parse("可用库存最高的物料 Top 10");
        assertEquals("available_inventory", intent.metricId());
        assertEquals(10, intent.topN());
    }

    @Test
    void mapsPurchaseRequestReleaseNotPurchaseOrder() {
        AskIntent intent = parser.parse("本期采购申请释放率是多少？");
        assertEquals("pr_release_rate", intent.metricId());
    }

    @Test
    void mapsUrgentAndMpsQuestions() {
        assertEquals("urgent_qty", parser.parse("本月紧急计划数量是多少？").metricId());
        assertEquals("mps_balance", parser.parse("本期MPS供需平衡怎么样？").metricId());
    }

    @Test
    void accuracyQuestionDoesNotGroupByMaterial() {
        AskIntent intent = parser.parse("本期物料计划准确率是多少？");
        assertEquals("mrp_accuracy", intent.metricId());
        assertEquals(null, intent.groupBy());
    }
}
