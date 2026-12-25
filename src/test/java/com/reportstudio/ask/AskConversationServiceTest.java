package com.reportstudio.ask;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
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

    @Test
    void acceptsAgentNotFoundWhenAgentCouldExplore() {
        Map<String, Object> answer = new java.util.LinkedHashMap<>();
        answer.put("kind", "not_found");
        answer.put("explorationAvailable", true);
        answer.put("conclusion", "未命中已发布指标。请继续检索元数据。");
        assertFalse(AskConversationService.needsMoreExploration(answer, true));
    }

    @Test
    void fallsBackForNotFoundOnlyWhenAgentCannotExplore() {
        Map<String, Object> answer = new java.util.LinkedHashMap<>();
        answer.put("kind", "not_found");
        answer.put("explorationAvailable", false);
        answer.put("conclusion", "未命中已发布指标。");
        assertTrue(AskConversationService.needsMoreExploration(answer, true));
        assertFalse(AskConversationService.needsMoreExploration(answer, false));
    }

    @Test
    void fallsBackForUnresolvedAgentAnswer() {
        Map<String, Object> answer = new java.util.LinkedHashMap<>();
        answer.put("kind", "unresolved");
        answer.put("needsExploration", true);
        assertTrue(AskConversationService.needsMoreExploration(answer, false));
    }

    @Test
    void convertsClarificationCandidatesToTableOptions() {
        Map<String, Object> answer = new java.util.LinkedHashMap<>();
        answer.put("kind", "clarification");
        answer.put("needsClarification", true);
        answer.put("missingFields", List.of("统计对象", "时间范围"));
        answer.put("candidates", List.of(
                Map.of("schema", "themetis_data", "name", "in_bom", "comment", "物料清单"),
                Map.of("schema", "themetis_data", "name", "inventory",
                        "matchedColumns", List.of(Map.of("name", "available_qty")))
        ));
        Map<String, Object> adapted = AskConversationService.adaptClarifications(answer);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> options = (List<Map<String, Object>>) adapted.get("clarifications");
        assertEquals(2, options.size());
        assertEquals("table", options.get(0).get("type"));
        assertEquals("themetis_data.in_bom", options.get(0).get("id"));
        assertEquals("物料清单", options.get(0).get("subtitle"));
        assertEquals("匹配字段 available_qty", options.get(1).get("subtitle"));
        assertEquals(List.of("统计对象", "时间范围"), adapted.get("missingFields"));
    }

    @Test
    void keepsAgentProvidedClarifications() {
        List<Map<String, String>> existing = List.of(
                Map.of("type", "metric", "id", "mrp_accuracy", "title", "物料计划准确率")
        );
        Map<String, Object> answer = new java.util.LinkedHashMap<>();
        answer.put("kind", "clarification");
        answer.put("clarifications", existing);
        answer.put("candidates", List.of(Map.of("schema", "s", "name", "t")));
        Map<String, Object> adapted = AskConversationService.adaptClarifications(answer);
        assertSame(existing, adapted.get("clarifications"));
    }

    @Test
    void infersKindForLegacyJavaAnswers() {
        Map<String, Object> certified = new java.util.LinkedHashMap<>();
        certified.put("certified", true);
        assertEquals("certified", AskConversationService.inferKind(certified));

        Map<String, Object> clarification = new java.util.LinkedHashMap<>();
        clarification.put("needsClarification", true);
        assertEquals("clarification", AskConversationService.inferKind(clarification));

        Map<String, Object> exploratory = new java.util.LinkedHashMap<>();
        exploratory.put("needsSqlConfirm", true);
        assertEquals("exploratory", AskConversationService.inferKind(exploratory));

        Map<String, Object> document = new java.util.LinkedHashMap<>();
        document.put("fromDocuments", true);
        assertEquals("general", AskConversationService.inferKind(document));

        Map<String, Object> unresolved = new java.util.LinkedHashMap<>();
        unresolved.put("needsExploration", true);
        assertEquals("unresolved", AskConversationService.inferKind(unresolved));
    }
}
