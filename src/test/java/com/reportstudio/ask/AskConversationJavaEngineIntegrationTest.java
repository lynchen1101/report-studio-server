package com.reportstudio.ask;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.reportstudio.observability.AskMetrics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AskConversationJavaEngineIntegrationTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private AskDataService askData;
    private AskExploreService explore;
    private SemanticAdminService semantic;
    private AskLlmClient llm;
    private AskAgentClient pythonAgent;
    private AskHistoryService history;
    private AskDocumentService documents;
    private AskMetrics metrics;
    private AskConversationService conversation;

    @BeforeEach
    void setUp() {
        askData = mock(AskDataService.class);
        explore = mock(AskExploreService.class);
        semantic = mock(SemanticAdminService.class);
        llm = mock(AskLlmClient.class);
        pythonAgent = mock(AskAgentClient.class);
        history = mock(AskHistoryService.class);
        documents = mock(AskDocumentService.class);
        metrics = new AskMetrics();
        SemanticCatalog view = mock(SemanticCatalog.class);
        when(view.version()).thenReturn("3.0.7");
        when(view.defaultTenant()).thenReturn("100008");
        when(view.defaultDatasourceId()).thenReturn(2L);
        when(view.metrics()).thenReturn(List.of());
        when(askData.lockedCatalog(any())).thenReturn(view);
        when(llm.enabled()).thenReturn(true);
        when(pythonAgent.enabled()).thenReturn(false);
        Map<String, Object> catalog = new LinkedHashMap<>();
        catalog.put("semanticVersion", "3.0.7");
        catalog.put("metrics", List.of(Map.of(
                "id", "mrp_accuracy",
                "title", "物料计划准确率",
                "sampleQuestions", List.of("本期物料计划准确率是多少？"))));
        when(semantic.publishedCatalogForAgent("3.0.7")).thenReturn(catalog);
        when(explore.search(anyString())).thenReturn(Map.of("tables", List.of()));
        when(explore.recalledExamples(anyString())).thenReturn(List.of());
        when(documents.answerIfMatched(anyString(), any())).thenReturn(null);
        when(history.saveTurn(anyString(), anyString(), anyMap()))
                .thenAnswer(invocation -> invocation.getArgument(2));
    }

    @AfterEach
    void tearDown() {
        AskQueryContext.clear();
    }

    @Test
    void configuredJavaEngineRunsFullCertifiedFlowThroughConversationService() {
        Map<String, Object> certified = new LinkedHashMap<>();
        certified.put("matched", true);
        certified.put("certified", true);
        certified.put("kind", "certified");
        certified.put("metricId", "mrp_accuracy");
        certified.put("queryId", "q-integration");
        certified.put("semanticVersion", "3.0.7");
        certified.put("tenantId", "100008");
        certified.put("datasourceId", 2L);
        certified.put("conclusion", "本期物料计划准确率为 95%。");
        certified.put("rows", List.of(Map.of("value", 95)));
        when(askData.queryPublished("本期准确率", "mrp_accuracy", "3.0.7"))
                .thenReturn(certified);
        when(llm.chat(anyList(), anyList())).thenReturn(new AskLlmClient.ChatResult(
                "",
                List.of(new AskLlmClient.ToolCall(
                        "call-1",
                        "run_certified_query",
                        "{\"question\":\"本期准确率\",\"metric_id\":\"mrp_accuracy\"}")),
                null));
        AskAgent javaAgent = new AskAgent(
                askData, explore, semantic, llm, metrics, mapper, 8, 120_000L);
        conversation = new AskConversationService(
                askData, explore, pythonAgent, history, documents, metrics,
                javaAgent, "java");
        AskConversationService.AskTurn turn = new AskConversationService.AskTurn(
                "本期准确率", "3.0.7", "c-integration", List.of(),
                null, null, null, false, null, null);

        Map<String, Object> answer = conversation.answer(turn);

        assertEquals("certified", answer.get("kind"));
        assertEquals(true, answer.get("matched"));
        assertEquals(true, answer.get("certified"));
        assertEquals("q-integration", answer.get("queryId"));
        assertEquals("java-agent", answer.get("runtime"));
        assertEquals("3.0.7", answer.get("semanticVersion"));
        assertEquals("100008", answer.get("tenantId"));
        assertEquals("c-integration", answer.get("conversationId"));
        assertEquals(95, ((Map<?, ?>) ((List<?>) answer.get("rows")).get(0)).get("value"));
        verify(llm, times(1)).chat(anyList(), anyList());
        verify(pythonAgent, never()).ask(any(AskConversationService.Prepared.class));
    }

    @Test
    void configuredJavaEngineReturnsExploratoryPreviewWithoutExecutingRows() {
        String sql = "select count(*) from dwd.mrp_plan";
        Map<String, Object> preview = new LinkedHashMap<>();
        preview.put("queryId", "");
        preview.put("sql", sql);
        preview.put("previewId", "preview-java-1");
        preview.put("matched", true);
        preview.put("certified", false);
        preview.put("needsSqlConfirm", true);
        preview.put("kind", "exploratory");
        preview.put("semanticVersion", "3.0.7");
        preview.put("tenantId", "100008");
        preview.put("datasourceId", 2L);
        preview.put("rows", List.of(Map.of("value", 1)));
        preview.put("columns", List.of("value"));
        preview.put("rowCount", 1);
        preview.put("conclusion", "已生成探索性只读 SQL，确认后才会执行查询。");
        when(explore.preview(sql)).thenReturn(preview);
        when(llm.chat(anyList(), anyList())).thenReturn(new AskLlmClient.ChatResult(
                "",
                List.of(new AskLlmClient.ToolCall(
                        "call-1",
                        "run_readonly_sql",
                        "{\"sql\":\"" + sql + "\",\"final\":true}")),
                null));
        AskAgent javaAgent = new AskAgent(
                askData, explore, semantic, llm, metrics, mapper, 8, 120_000L);
        conversation = new AskConversationService(
                askData, explore, pythonAgent, history, documents, metrics,
                javaAgent, "java");
        AskConversationService.AskTurn turn = new AskConversationService.AskTurn(
                "BOM 有多少条？", "3.0.7", "c-preview", List.of(),
                null, null, null, false, null, null);

        Map<String, Object> answer = conversation.answer(turn);

        assertEquals("exploratory", answer.get("kind"));
        assertEquals(sql, answer.get("sql"));
        assertEquals("preview-java-1", answer.get("previewId"));
        assertEquals(true, answer.get("needsSqlConfirm"));
        assertEquals(false, answer.get("certified"));
        assertEquals(List.of(), answer.get("rows"));
        assertEquals(List.of(), answer.get("columns"));
        assertEquals(0, answer.get("rowCount"));
        assertEquals("java-agent", answer.get("runtime"));
        verify(llm, times(1)).chat(anyList(), anyList());
        verify(pythonAgent, never()).ask(any(AskConversationService.Prepared.class));
    }

    @Test
    void configuredJavaEngineClarificationPassesCandidatesToServerAdapter() {
        when(explore.search(anyString())).thenReturn(Map.of(
                "tables", List.of(Map.of(
                        "schema", "dwd",
                        "name", "mrp_plan",
                        "comment", "物料计划"),
                        Map.of("schema", "dwd", "name", "mrp_actual"))));
        when(llm.chat(anyList(), anyList())).thenReturn(
                new AskLlmClient.ChatResult("", List.of(new AskLlmClient.ToolCall(
                        "call-1", "search_ask_tables", "{\"query\":\"欠料\"}")), null),
                new AskLlmClient.ChatResult("", List.of(new AskLlmClient.ToolCall(
                        "call-2", "respond",
                        "{\"kind\":\"clarification\",\"conclusion\":\"请确认统计对象\","
                                + "\"missing_fields\":[\"统计对象\"]}")), null));
        AskAgent javaAgent = new AskAgent(
                askData, explore, semantic, llm, metrics, mapper, 8, 120_000L);
        conversation = new AskConversationService(
                askData, explore, pythonAgent, history, documents, metrics,
                javaAgent, "java");
        AskConversationService.AskTurn turn = new AskConversationService.AskTurn(
                "欠料情况怎么样？", "3.0.7", "c-clarify", List.of(),
                null, null, null, false, null, null);

        Map<String, Object> answer = conversation.answer(turn);

        assertEquals("clarification", answer.get("kind"));
        assertEquals(true, answer.get("needsClarification"));
        assertEquals(List.of("统计对象"), answer.get("missingFields"));
        assertEquals("请确认统计对象", answer.get("conclusion"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> clarifications =
                (List<Map<String, Object>>) answer.get("clarifications");
        assertEquals(2, clarifications.size());
        assertEquals("table", clarifications.get(0).get("type"));
        assertEquals("dwd.mrp_plan", clarifications.get(0).get("id"));
        assertEquals("物料计划", clarifications.get(0).get("subtitle"));
        assertEquals("java-agent", answer.get("runtime"));
        verify(llm, times(2)).chat(anyList(), anyList());
        verify(pythonAgent, never()).ask(any(AskConversationService.Prepared.class));
    }
}
