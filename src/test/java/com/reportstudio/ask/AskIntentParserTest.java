package com.reportstudio.ask;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;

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
        assertEquals("DUN-DAY", intent.figureCode());
    }

    @Test
    void accuracyRespectsOnlyDayAndTimeFigures() {
        assertEquals("DUN-DAY", parser.parse("DUN-DAY 各一级品类准确率").figureCode());
        AskIntent time = parser.parse("DUN-TIME 各一级品类准确率");
        assertEquals("mrp_accuracy", time.metricId());
        assertEquals("DUN-TIME", time.figureCode());
        AskIntent week = parser.parse("DUN-WEEK 各一级品类准确率");
        assertEquals("mrp_accuracy", week.metricId());
        assertEquals("DUN-WEEK", week.figureCode());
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

    @Test
    void usesGlossaryMetricAliasesDimensionAliasesAndTimePhrases() {
        ObjectMapper mapper = new ObjectMapper();
        SemanticCatalog custom = new SemanticCatalog(mapper);
        ObjectNode root = (ObjectNode) custom.root().deepCopy();
        ObjectNode glossary = mapper.createObjectNode();
        ObjectNode aliases = glossary.putObject("aliases");
        ObjectNode metrics = aliases.putObject("metrics");
        ArrayNode metricAliases = metrics.putArray("mrp_accuracy");
        metricAliases.add("命中率");
        ObjectNode dimensions = aliases.putObject("dimensions");
        ArrayNode orgAliases = dimensions.putArray("organization_code");
        orgAliases.add("生产基地");
        ArrayNode time = glossary.putArray("time");
        ObjectNode lastMonth = time.addObject();
        lastMonth.put("id", "last_month");
        lastMonth.putArray("phrases").add("上月");
        lastMonth.put("resolve", "previous_calendar_month");
        glossary.putArray("terms").addObject()
                .put("term", "命中术语")
                .put("definition", "用于验证术语绑定指标")
                .put("metricId", "mrp_accuracy");
        root.set("glossary", glossary);
        custom.replace(root, custom.version());
        Clock clock = Clock.fixed(Instant.parse("2026-12-29T10:00:00Z"), ZoneId.of("Asia/Shanghai"));
        AskIntentParser customParser = new AskIntentParser(custom, clock);

        AskIntent intent = customParser.parse("上月按生产基地看命中率是多少？");

        assertEquals("mrp_accuracy", intent.metricId());
        assertEquals("organization_code", intent.groupBy());
        assertEquals("2026-11-01", intent.startDate());
        assertEquals("2026-11-30", intent.endDate());
        assertEquals(false, intent.latestPeriod());
        assertEquals("mrp_accuracy", customParser.parse("命中术语是多少？").metricId());
    }
}
