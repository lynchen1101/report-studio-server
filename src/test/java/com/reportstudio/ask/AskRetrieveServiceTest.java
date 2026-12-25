package com.reportstudio.ask;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;

class AskRetrieveServiceTest {
    @Test
    void expandsGlossaryAndMetricAliases() {
        List<String> keys = AskRetrieveService.expandKeys("物料清单有多少条？", List.of(
                List.of("物料清单", "BOM", "in_bom"),
                List.of("即时库存", "库存")
        ));
        assertTrue(keys.stream().anyMatch(item -> item.equalsIgnoreCase("BOM")));
        assertTrue(keys.contains("in_bom") || keys.contains("物料清单"));
    }

    @Test
    void scoresBomTableHigherThanUnrelatedTable() {
        AskRetrieveService.RetrieveDoc bom = new AskRetrieveService.RetrieveDoc(
                "table", "themetis_data.in_bom", "themetis_data.in_bom", "in_bom 物料清单",
                Map.of("schema", "themetis_data", "name", "in_bom", "comment", "物料清单"));
        AskRetrieveService.RetrieveDoc other = new AskRetrieveService.RetrieveDoc(
                "table", "themetis_data.unrelated_log", "themetis_data.unrelated_log", "unrelated_log 日志",
                Map.of("schema", "themetis_data", "name", "unrelated_log", "comment", "日志"));
        List<String> keys = AskRetrieveService.expandKeys("BOM 有多少条？", List.of(List.of("物料清单", "BOM", "in_bom")));
        int bomScore = AskRetrieveService.scoreDoc(bom, "BOM 有多少条？", keys);
        int otherScore = AskRetrieveService.scoreDoc(other, "BOM 有多少条？", keys);
        assertTrue(bomScore > otherScore);
        assertTrue(bomScore >= 28);
    }

    @Test
    void recallsSimilarConfirmedQuestion() {
        List<String> keys = AskRetrieveService.expandKeys("in_bom 一共有多少条", List.of());
        int close = AskRetrieveService.exampleScore("in_bom 一共有多少条", "themetis_data.in_bom 有多少条？", keys);
        int far = AskRetrieveService.exampleScore("in_bom 一共有多少条", "本期物料计划准确率是多少？", keys);
        assertTrue(close > far);
        assertTrue(close >= 28);
    }

    @Test
    void trigramSimilarityPrefersOverlappingChinese() {
        double close = AskRetrieveService.trigramSimilarity("任务令时欠齐套率", "任务令时欠齐套率目前没有已发布认证口径");
        double far = AskRetrieveService.trigramSimilarity("任务令时欠齐套率", "销售订单发货数量");
        assertTrue(close > far);
    }
}
