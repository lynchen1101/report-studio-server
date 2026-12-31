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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AskConversationJavaEngineTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private AskDataService askData;
    private AskExploreService explore;
    private AskAgentClient pythonAgent;
    private AskHistoryService history;
    private AskDocumentService documents;
    private AskAgent javaAgent;
    private AskMetrics metrics;
    private SemanticCatalog catalog;

    @BeforeEach
    void setUp() {
        askData = mock(AskDataService.class);
        explore = mock(AskExploreService.class);
        pythonAgent = mock(AskAgentClient.class);
        history = mock(AskHistoryService.class);
        documents = mock(AskDocumentService.class);
        javaAgent = mock(AskAgent.class);
        metrics = new AskMetrics();
        catalog = mock(SemanticCatalog.class);
        when(catalog.version()).thenReturn("3.0.7");
        when(catalog.defaultTenant()).thenReturn("100008");
        when(catalog.defaultDatasourceId()).thenReturn(2L);
        when(askData.lockedCatalog(any())).thenReturn(catalog);
        when(catalog.metrics()).thenReturn(List.of());
        when(explore.search(anyString())).thenReturn(Map.of("tables", List.of()));
        when(explore.recalledExamples(anyString())).thenReturn(List.of());
        when(documents.answerIfMatched(anyString(), any())).thenReturn(null);
        when(history.saveTurn(anyString(), anyString(), anyMap()))
                .thenAnswer(invocation -> invocation.getArgument(2));
        when(javaAgent.enabled()).thenReturn(true);
    }

    @AfterEach
    void tearDown() {
        AskQueryContext.clear();
    }

    private AskConversationService.AskTurn turn(String question) {
        return turn(question, "c-java");
    }

    private AskConversationService.AskTurn turn(String question, String conversationId) {
        return new AskConversationService.AskTurn(question, "3.0.7", conversationId,
                List.of(), null, null, null, false, null, null);
    }

    @Test
    void javaEngineOwnsTheAnswerAndSkipsLegacyExplorationFallback() {
        Map<String, Object> engineAnswer = new LinkedHashMap<>();
        engineAnswer.put("kind", "unresolved");
        engineAnswer.put("matched", false);
        engineAnswer.put("certified", false);
        engineAnswer.put("needsExploration", true);
        engineAnswer.put("explorationAvailable", true);
        engineAnswer.put("semanticVersion", "3.0.7");
        engineAnswer.put("conclusion", "未命中已发布指标。请继续检索元数据。");
        when(javaAgent.ask(any(AskConversationService.Prepared.class), any()))
                .thenReturn(engineAnswer);
        AskConversationService conversation = new AskConversationService(
                askData, explore, pythonAgent, history, documents, metrics, javaAgent, "java");

        Map<String, Object> answer = conversation.answer(turn("库存周转率是多少"));

        assertEquals("unresolved", answer.get("kind"));
        verify(javaAgent).ask(any(AskConversationService.Prepared.class), any());
        verify(pythonAgent, never()).ask(any(AskConversationService.Prepared.class));
        verify(explore, never()).answer(anyString(), anyString());
        verify(explore, never()).answer(anyString(), anyString(), anyString(), anyString());
        assertTrue(metrics.snapshot().getOrDefault("ask.engine.java.calls", 0L) >= 1L);
        assertTrue(metrics.snapshot().getOrDefault("ask.agent.calls", 0L) >= 1L);
    }

    @Test
    void javaEngineFailureFallsBackOnlyToDeterministicJavaQuery() {
        when(javaAgent.ask(any(AskConversationService.Prepared.class), any()))
                .thenThrow(new IllegalStateException("问数模型调用失败：超时"));
        Map<String, Object> deterministic = new LinkedHashMap<>();
        deterministic.put("kind", "certified");
        deterministic.put("matched", true);
        deterministic.put("certified", true);
        deterministic.put("queryId", "q-det");
        deterministic.put("semanticVersion", "3.0.7");
        deterministic.put("conclusion", "规则命中的认证结果");
        when(askData.previewQuestion(eq(catalog), eq("本期准确率"), any()))
                .thenReturn(deterministic);
        AskConversationService conversation = new AskConversationService(
                askData, explore, pythonAgent, history, documents, metrics, javaAgent, "java");

        Map<String, Object> answer = conversation.answer(turn("本期准确率"));

        assertEquals("certified", answer.get("kind"));
        assertEquals("q-det", answer.get("queryId"));
        assertEquals("java-fallback", answer.get("runtime"));
        verify(pythonAgent, never()).ask(any(AskConversationService.Prepared.class));
        verify(explore, never()).answer(anyString(), anyString());
        verify(explore, never()).answer(anyString(), anyString(), anyString(), anyString());
        assertTrue(metrics.snapshot().getOrDefault("ask.engine.java.fallback", 0L) >= 1L);
    }

    @Test
    void canaryRoutesNewConversationByStableConversationBucketOnly() {
        String javaConversation = null;
        String pythonConversation = null;
        for (int i = 0; i < 10_000 && (javaConversation == null || pythonConversation == null); i++) {
            String candidate = "c-canary-" + i;
            int bucket = AskEngineCanary.bucket(candidate);
            if (bucket < 50 && javaConversation == null) {
                javaConversation = candidate;
            } else if (bucket >= 50 && pythonConversation == null) {
                pythonConversation = candidate;
            }
        }
        assertTrue(javaConversation != null && pythonConversation != null);

        Map<String, Object> javaAnswer = new LinkedHashMap<>();
        javaAnswer.put("kind", "unresolved");
        javaAnswer.put("matched", false);
        javaAnswer.put("conclusion", "Java canary");
        when(javaAgent.ask(any(AskConversationService.Prepared.class), any()))
                .thenReturn(javaAnswer);
        Map<String, Object> pythonAnswer = new LinkedHashMap<>();
        pythonAnswer.put("kind", "certified");
        pythonAnswer.put("matched", true);
        pythonAnswer.put("certified", true);
        pythonAnswer.put("conclusion", "Python baseline");
        pythonAnswer.put("queryId", "q-python");
        when(pythonAgent.enabled()).thenReturn(true);
        when(pythonAgent.ask(any(AskConversationService.Prepared.class)))
                .thenReturn(pythonAnswer);

        AskConversationService conversation = new AskConversationService(
                askData, explore, pythonAgent, history, documents, metrics,
                javaAgent, "python", 50);

        Map<String, Object> javaResult = conversation.answer(turn("本期准确率", javaConversation));
        assertEquals("unresolved", javaResult.get("kind"));
        verify(javaAgent).ask(any(AskConversationService.Prepared.class), any());

        Map<String, Object> pythonResult = conversation.answer(turn("本期准确率", pythonConversation));
        assertEquals("certified", pythonResult.get("kind"));
        verify(pythonAgent, times(1)).ask(any(AskConversationService.Prepared.class));
        verify(javaAgent, times(1)).ask(any(AskConversationService.Prepared.class), any());
        assertTrue(metrics.snapshot().getOrDefault("ask.engine.canary.java", 0L) >= 1L);
    }

    @Test
    void existingConversationStaysOnPythonDuringPartialCanary() {
        String javaBucketId = null;
        for (int i = 0; i < 10_000 && javaBucketId == null; i++) {
            String candidate = "c-existing-" + i;
            if (AskEngineCanary.bucket(candidate) < 50) {
                javaBucketId = candidate;
            }
        }
        assertTrue(javaBucketId != null);
        when(pythonAgent.enabled()).thenReturn(true);
        Map<String, Object> pythonAnswer = new LinkedHashMap<>();
        pythonAnswer.put("kind", "certified");
        pythonAnswer.put("matched", true);
        pythonAnswer.put("certified", true);
        pythonAnswer.put("queryId", "q-python");
        when(pythonAgent.ask(any(AskConversationService.Prepared.class)))
                .thenReturn(pythonAnswer);
        AskConversationService conversation = new AskConversationService(
                askData, explore, pythonAgent, history, documents, metrics,
                javaAgent, "python", 50);
        AskConversationService.AskHistoryItem previous = new AskConversationService.AskHistoryItem(
                "user", "上一问", null, null, null, null, null);
        AskConversationService.AskTurn existing = new AskConversationService.AskTurn(
                "换成上月", "3.0.7", javaBucketId, List.of(previous),
                null, null, null, false, null, null);

        Map<String, Object> answer = conversation.answer(existing);

        assertEquals("certified", answer.get("kind"));
        verify(pythonAgent).ask(any(AskConversationService.Prepared.class));
        verify(javaAgent, never()).ask(any(AskConversationService.Prepared.class), any());
    }

    @Test
    void javaDefaultDoesNotRunLegacyClarificationWhenPythonAgentUrlIsEmpty() {
        Map<String, Object> javaAnswer = new LinkedHashMap<>();
        javaAnswer.put("kind", "certified");
        javaAnswer.put("matched", true);
        javaAnswer.put("certified", true);
        javaAnswer.put("queryId", "q-cutover");
        javaAnswer.put("conclusion", "cutover certified");
        when(javaAgent.ask(any(AskConversationService.Prepared.class), any()))
                .thenReturn(javaAnswer);
        when(pythonAgent.enabled()).thenReturn(false);
        AskConversationService conversation = new AskConversationService(
                askData, explore, pythonAgent, history, documents, metrics,
                javaAgent, "java");

        Map<String, Object> answer = conversation.answer(turn("可用库存按月分布"));

        assertEquals("certified", answer.get("kind"));
        assertEquals("q-cutover", answer.get("queryId"));
        verify(javaAgent).ask(any(AskConversationService.Prepared.class), any());
        verify(pythonAgent, never()).ask(any(AskConversationService.Prepared.class));
    }
}
