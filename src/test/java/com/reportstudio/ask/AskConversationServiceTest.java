package com.reportstudio.ask;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AskConversationServiceTest {
    @Test
    void detectsFollowUpAndRewritesWithPreviousMetric() {
        List<AskConversationService.AskHistoryItem> history = List.of(
                new AskConversationService.AskHistoryItem("user", "本期物料计划准确率是多少？", null, null, null, null, null),
                new AskConversationService.AskHistoryItem("assistant", "准确率 167.25%", "mrp_accuracy", "w-20261207", "select 1", null, true)
        );
        assertTrue(AskConversationService.isFollowUp("按组织拆开", history));
        assertFalse(AskConversationService.isFollowUp("你能做什么？", history));
        String rewritten = AskConversationService.rewrite("按组织拆开", history);
        assertTrue(rewritten.contains("本期物料计划准确率是多少？"));
        assertTrue(rewritten.contains("mrp_accuracy"));
        assertTrue(rewritten.contains("按组织拆开"));
    }

    @Test
    void keepsStandaloneQuestion() {
        List<AskConversationService.AskHistoryItem> history = List.of(
                new AskConversationService.AskHistoryItem("user", "本期物料计划准确率是多少？", null, null, null, null, null)
        );
        assertFalse(AskConversationService.isFollowUp("themetis_data.in_bom 有多少条 BOM？", history));
    }

    @Test
    void extractsBomKeyword() {
        assertTrue(AskExploreService.keywordsOf("BOM 有多少条？").stream().anyMatch(item -> item.equalsIgnoreCase("BOM")));
    }

    @Test
    void extractsKittingTermsFromChartRequest() {
        List<String> keywords = AskExploreService.keywordsOf("我想做一个任务令时欠齐套率的图表");
        assertTrue(keywords.contains("任务令"));
        assertTrue(keywords.contains("齐套率") || keywords.contains("齐套"));
        assertTrue(keywords.contains("时欠") || keywords.contains("欠齐套率"));
    }

    @Test
    void treatsOldRefusalAsNeedForExploration() {
        Map<String, Object> answer = new java.util.LinkedHashMap<>();
        answer.put("matched", false);
        answer.put("conclusion", "这个问题还没有对上已建设的指标口径。请换一种问法，或从右侧指标中选择。");
        assertTrue(AskConversationService.needsMoreExploration(answer));
    }

    @Test
    void treatsExplorationFlagAsNeedForQueryOrGuide() {
        Map<String, Object> answer = new java.util.LinkedHashMap<>();
        answer.put("matched", false);
        answer.put("needsExploration", true);
        answer.put("conclusion", "未命中已发布指标。请继续检索元数据。");
        assertTrue(AskConversationService.needsMoreExploration(answer));
    }
}
