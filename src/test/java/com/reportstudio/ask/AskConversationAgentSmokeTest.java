package com.reportstudio.ask;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.reportstudio.observability.AskMetrics;
import com.reportstudio.observability.RequestContext;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AskConversationAgentSmokeTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private HttpServer server;
    private final AtomicReference<String> responseBody = new AtomicReference<>("{}");
    private final AtomicReference<Integer> responseStatus = new AtomicReference<>(200);
    private final AtomicReference<String> lastRequest = new AtomicReference<>("");
    private final AtomicReference<String> lastRequestIdHeader = new AtomicReference<>("");
    private final AtomicInteger requestCount = new AtomicInteger();

    private AskDataService askData;
    private AskExploreService explore;
    private AskHistoryService history;
    private AskDocumentService documents;
    private AskConversationService conversation;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ask", exchange -> {
            lastRequest.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            lastRequestIdHeader.set(exchange.getRequestHeaders().getFirst("X-Request-Id"));
            requestCount.incrementAndGet();
            byte[] bytes = responseBody.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(responseStatus.get(), bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();

        AskAgentClient agent = new AskAgentClient(
                "http://127.0.0.1:" + server.getAddress().getPort(),
                mapper
        );
        askData = mock(AskDataService.class);
        explore = mock(AskExploreService.class);
        history = mock(AskHistoryService.class);
        documents = mock(AskDocumentService.class);
        SemanticCatalog catalog = mock(SemanticCatalog.class);
        when(askData.lockedCatalog(any())).thenReturn(catalog);
        when(catalog.metrics()).thenReturn(List.of());
        when(explore.search(anyString())).thenReturn(Map.of("tables", List.of()));
        when(explore.recalledExamples(anyString())).thenReturn(List.of());
        when(documents.answerIfMatched(anyString(), any())).thenReturn(null);
        when(history.saveTurn(anyString(), anyString(), anyMap()))
                .thenAnswer(invocation -> invocation.getArgument(2));
        RequestContext.set("req-smoke");
        conversation = new AskConversationService(askData, explore, agent, history, documents, new AskMetrics());
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
        AskQueryContext.clear();
        RequestContext.clear();
    }

    @Test
    void forwardsCertifiedAgentAnswerAndScope() throws Exception {
        agentResponse(200, Map.of(
                "kind", "certified",
                "matched", true,
                "certified", true,
                "conclusion", "本期物料计划准确率为 95%。",
                "metricId", "mrp_accuracy",
                "queryId", "q-agent-1",
                "semanticVersion", "3.0.7",
                "rows", List.of()
        ));

        Map<String, Object> answer = conversation.answer(askTurn());

        assertEquals("certified", answer.get("kind"));
        assertEquals(true, answer.get("matched"));
        assertEquals(true, answer.get("certified"));
        assertEquals("c-smoke", answer.get("conversationId"));
        assertEquals("req-smoke", answer.get("requestId"));
        assertEquals("req-smoke", lastRequestIdHeader.get());
        verify(explore, never()).search(anyString());
        assertEquals(1, requestCount.get());
        JsonNode payload = mapper.readTree(lastRequest.get());
        assertEquals("3.0.7", payload.path("semanticVersion").asText());
        assertEquals("本期物料计划准确率是多少？", payload.path("question").asText());
        assertEquals("100008", payload.path("tenantId").asText());
    }

    @Test
    void returnsExploratoryPreviewAndExecutesConfirmedSqlOnServer() {
        agentResponse(200, Map.of(
                "kind", "exploratory",
                "matched", true,
                "certified", false,
                "needsSqlConfirm", true,
                "sql", "select 1 from dwd.mrp_plan limit 5",
                "rows", List.of(),
                "columns", List.of(),
                "previewId", "preview-1",
                "conclusion", "已生成探索性只读 SQL，请确认后再执行查询。",
                "semanticVersion", "3.0.7"
        ));

        Map<String, Object> preview = conversation.answer(askTurn());

        assertEquals("exploratory", preview.get("kind"));
        assertEquals(true, preview.get("needsSqlConfirm"));
        assertEquals("select 1 from dwd.mrp_plan limit 5", preview.get("sql"));
        assertEquals("preview-1", preview.get("previewId"));
        assertEquals("c-smoke", preview.get("conversationId"));

        Map<String, Object> confirmed = new LinkedHashMap<>();
        confirmed.put("kind", "exploratory");
        confirmed.put("matched", true);
        confirmed.put("certified", false);
        confirmed.put("queryId", "q-confirmed");
        confirmed.put("sql", "select 1 from dwd.mrp_plan limit 5");
        confirmed.put("columns", List.of("value"));
        confirmed.put("rows", List.of(Map.of("value", 1)));
        confirmed.put("rowCount", 1);
        confirmed.put("semanticVersion", "3.0.7");
        when(explore.confirm(anyString(), anyString(), any(), any())).thenReturn(confirmed);

        Map<String, Object> result = conversation.answer(confirmTurn());

        assertEquals("q-confirmed", result.get("queryId"));
        assertEquals(1, ((List<?>) result.get("rows")).size());
        verify(explore).confirm(
                anyString(),
                eq("select 1 from dwd.mrp_plan limit 5"),
                eq("3.0.7"),
                eq("preview-1")
        );
        assertEquals(1, requestCount.get());
    }

    @Test
    void translatesAgentClarificationCandidatesForWeb() {
        Map<String, Object> agentAnswer = new LinkedHashMap<>();
        agentAnswer.put("kind", "clarification");
        agentAnswer.put("matched", false);
        agentAnswer.put("certified", false);
        agentAnswer.put("needsClarification", true);
        agentAnswer.put("missingFields", List.of("统计对象"));
        agentAnswer.put("candidates", List.of(
                Map.of("schema", "dwd", "name", "mrp_plan", "comment", "物料计划")
        ));
        agentAnswer.put("conclusion", "请确认统计对象");
        agentAnswer.put("semanticVersion", "3.0.7");
        agentResponse(200, agentAnswer);

        Map<String, Object> result = conversation.answer(askTurn());

        assertEquals("clarification", result.get("kind"));
        assertEquals(List.of("统计对象"), result.get("missingFields"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> options = (List<Map<String, Object>>) result.get("clarifications");
        assertEquals(1, options.size());
        assertEquals("table", options.get(0).get("type"));
        assertEquals("dwd.mrp_plan", options.get(0).get("id"));
        assertEquals("物料计划", options.get(0).get("subtitle"));
    }

    @Test
    void respectsAgentNotFoundInsteadOfServerFallback() {
        when(explore.canExplore()).thenReturn(true);
        Map<String, Object> agentAnswer = new LinkedHashMap<>();
        agentAnswer.put("kind", "not_found");
        agentAnswer.put("matched", false);
        agentAnswer.put("certified", false);
        agentAnswer.put("needsExploration", true);
        agentAnswer.put("explorationAvailable", true);
        agentAnswer.put("conclusion", "未命中已发布指标。请继续检索元数据。");
        agentAnswer.put("candidates", List.of(Map.of("schema", "dwd", "name", "mrp_plan")));
        agentAnswer.put("semanticVersion", "3.0.7");
        agentResponse(200, agentAnswer);

        Map<String, Object> result = conversation.answer(askTurn());

        assertEquals("not_found", result.get("kind"));
        assertEquals(1, ((List<?>) result.get("candidates")).size());
        assertFalse(Boolean.TRUE.equals(result.get("needsClarification")));
        verify(explore, never()).answer(anyString(), any());
    }

    @Test
    void fallsBackToJavaWhenAgentReturnsStructuredError() {
        agentResponse(503, Map.of(
                "detail", "Report Studio 不可用",
                "errorCode", "STUDIO_UNAVAILABLE",
                "retryable", true,
                "requestId", "req-agent-1"
        ));
        Map<String, Object> javaAnswer = new LinkedHashMap<>();
        javaAnswer.put("matched", true);
        javaAnswer.put("certified", true);
        javaAnswer.put("queryId", "q-java");
        javaAnswer.put("sql", "select 1");
        javaAnswer.put("conclusion", "Java 规则引擎回退回答");
        when(askData.ask(anyString(), any(), any())).thenReturn(javaAnswer);

        Map<String, Object> result = conversation.answer(askTurn());

        assertTrue(Boolean.TRUE.equals(result.get("matched")));
        assertEquals("q-java", result.get("queryId"));
        assertEquals("Java 规则引擎回退回答", result.get("conclusion"));
        assertEquals("certified", result.get("kind"));
        verify(askData).ask(eq("本期物料计划准确率是多少？"), eq("3.0.7"), isNull());
        assertEquals(1, requestCount.get());
    }

    private void agentResponse(int status, Map<String, Object> body) {
        try {
            responseStatus.set(status);
            responseBody.set(mapper.writeValueAsString(body));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static AskConversationService.AskTurn askTurn() {
        return new AskConversationService.AskTurn(
                "本期物料计划准确率是多少？",
                "3.0.7",
                "c-smoke",
                List.of(),
                null,
                null,
                "100008",
                null,
                null,
                null
        );
    }

    private static AskConversationService.AskTurn confirmTurn() {
        return new AskConversationService.AskTurn(
                "本期物料计划准确率是多少？",
                "3.0.7",
                "c-smoke",
                List.of(),
                null,
                null,
                "100008",
                true,
                "select 1 from dwd.mrp_plan limit 5",
                "preview-1"
        );
    }
}
