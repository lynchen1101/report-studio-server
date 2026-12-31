package com.reportstudio.ask;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AskFlowStateTest {
    private static AskFlowState state() {
        return new AskFlowState("3.0.7", "100008", 2L,
                "mrp_accuracy", null, "java-agent");
    }

    private static Map<String, Object> certified(String queryId) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("matched", true);
        result.put("certified", true);
        result.put("queryId", queryId);
        result.put("semanticVersion", "3.0.7");
        result.put("tenantId", "100008");
        return result;
    }

    @Test
    void certifiedSuccessIsTerminalAndCannotBeOverwrittenByLaterMiss() {
        AskFlowState state = state();
        assertTrue(state.recordCertified(certified("q-1")));
        assertFalse(state.recordCertified(Map.of("matched", false)));
        assertEquals(AskFlowState.Terminal.CERTIFIED, state.terminal());

        Map<String, Object> answer = state.buildAnswer("本期准确率", "c-1");
        assertEquals("certified", answer.get("kind"));
        assertEquals("q-1", answer.get("queryId"));
        assertEquals("java-agent", answer.get("runtime"));
        assertEquals("100008", answer.get("tenantId"));
        assertEquals("3.0.7", answer.get("semanticVersion"));
        assertEquals("c-1", answer.get("conversationId"));
    }

    @Test
    void unmatchedCertifiedCanContinueButDoesNotEraseLaterSuccess() {
        AskFlowState state = state();
        assertFalse(state.recordCertified(Map.of("matched", false)));
        assertNull(state.terminal());
        assertTrue(state.recordCertified(certified("q-2")));
        assertEquals("q-2", state.buildAnswer("问题", null).get("queryId"));
    }

    @Test
    void finalSqlPreviewOwnsTheTerminalAndLaterRespondIsIgnored() {
        AskFlowState state = state();
        Map<String, Object> preview = new LinkedHashMap<>();
        preview.put("sql", "select count(*) from dwd.mrp_plan");
        preview.put("needsSqlConfirm", true);
        preview.put("conclusion", "待确认");
        assertTrue(state.recordSqlPreview(preview, true));

        assertFalse(state.recordResponse("clarification", "请确认时间范围", List.of("时间范围")));
        Map<String, Object> answer = state.buildAnswer("库存有多少", "c-2");
        assertEquals("exploratory", answer.get("kind"));
        assertEquals("select count(*) from dwd.mrp_plan", answer.get("sql"));
        assertEquals(true, answer.get("needsSqlConfirm"));
        assertEquals(true, answer.get("matched"));
        assertEquals(false, answer.get("certified"));
        assertEquals(List.of(), answer.get("rows"));
        assertEquals(List.of(), answer.get("columns"));
        assertEquals(0, answer.get("rowCount"));
        assertNull(answer.get("needsClarification"));
    }

    @Test
    void respondTerminalCannotBeOverwrittenByLaterSqlPreview() {
        AskFlowState state = state();
        assertTrue(state.recordResponse("clarification", "请确认统计对象", List.of("统计对象")));
        assertFalse(state.recordSqlPreview(Map.of("sql", "select 1"), true));

        Map<String, Object> answer = state.buildAnswer("欠料情况", "c-3");
        assertEquals("clarification", answer.get("kind"));
        assertEquals(true, answer.get("needsClarification"));
        assertEquals(List.of("统计对象"), answer.get("missingFields"));
        assertNull(answer.get("sql"));
    }

    @Test
    void nonFinalSqlRunsNeverBecomePrimaryAndLeaveStateUnresolved() {
        AskFlowState state = state();
        assertFalse(state.recordSqlPreview(Map.of("sql", "select 1"), false));
        assertEquals(1, state.sqlRuns().size());
        assertNull(state.primarySql());
        assertNull(state.terminal());

        Map<String, Object> answer = state.buildAnswer("问题", null);
        assertEquals("unresolved", answer.get("kind"));
        assertNull(answer.get("sql"));
    }

    @Test
    void onlyFirstFinalSqlRunIsAccepted() {
        AskFlowState state = state();
        assertTrue(state.recordSqlPreview(Map.of("sql", "select a"), true));
        assertFalse(state.recordSqlPreview(Map.of("sql", "select b"), false));
        assertFalse(state.recordSqlPreview(Map.of("sql", "select c"), true));
        assertEquals("select a", state.buildAnswer("问题", null).get("sql"));
    }

    @Test
    void toolErrorWithAssistantTextDoesNotBecomeGeneralAnswer() {
        AskFlowState state = state();
        state.recordAssistantText("数据服务暂不可用，请稍后再试");
        state.recordToolError("run_certified_query", "STUDIO_UNAVAILABLE", "服务不可用", true);

        Map<String, Object> answer = state.buildAnswer("问题", null);
        assertEquals("unresolved", answer.get("kind"));
        assertEquals(false, answer.get("matched"));
        assertEquals(false, answer.get("certified"));
        assertEquals(true, answer.get("needsExploration"));
        assertTrue(String.valueOf(answer.get("conclusion")).contains("当前知识未覆盖"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> errors = (List<Map<String, Object>>) answer.get("toolErrors");
        assertEquals("STUDIO_UNAVAILABLE", errors.get(0).get("code"));
        assertEquals("run_certified_query", errors.get(0).get("tool"));
    }

    @Test
    void capabilityAnswerUsesCatalogSummary() {
        AskFlowState state = state();
        Map<String, Object> metric = new LinkedHashMap<>();
        metric.put("id", "mrp_accuracy");
        metric.put("title", "物料计划准确率");
        metric.put("sampleQuestions", List.of("本期物料计划准确率是多少？"));
        state.recordCatalog(Map.of("metrics", List.of(metric)));
        assertTrue(state.recordResponse("capability", "我可以回答已发布指标", null));

        Map<String, Object> answer = state.buildAnswer("你能做什么", null);
        assertEquals("capability", answer.get("kind"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> suggestions =
                (List<Map<String, Object>>) answer.get("suggestions");
        assertEquals("mrp_accuracy", suggestions.get(0).get("id"));
        assertEquals(List.of("本期物料计划准确率是多少？"), answer.get("sampleQuestions"));
    }

    @Test
    void notFoundKeepsCandidatesAndExplorationAvailable() {
        AskFlowState state = state();
        state.mergeCandidates(List.of(Map.of("schema", "dwd", "name", "mrp_plan")));
        state.mergeCandidates(List.of(
                Map.of("schema", "dwd", "name", "mrp_plan"),
                Map.of("schema", "dwd", "name", "mrp_actual")));
        assertTrue(state.recordResponse("not_found", "没有合适口径", null));
        Map<String, Object> answer = state.buildAnswer("库存周转率", null);
        assertEquals("not_found", answer.get("kind"));
        assertEquals(true, answer.get("needsExploration"));
        assertEquals(true, answer.get("explorationAvailable"));
        assertEquals(2, state.candidates().size());
    }

    @Test
    void invalidResponseKindIsRejected() {
        AskFlowState state = state();
        assertThrows(IllegalArgumentException.class,
                () -> state.recordResponse("bogus", "x", null));
        assertThrows(IllegalArgumentException.class,
                () -> state.recordResponse("clarification", " ", null));
        assertNull(state.terminal());
    }
}
