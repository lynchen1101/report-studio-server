package com.reportstudio.ask;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AskLlmClientTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private AskLlmClient clientFor(String responseBody, int status,
                                   AtomicReference<String> requestBody,
                                   AtomicInteger requests) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            requests.incrementAndGet();
            byte[] bytes = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
        LlmSettingsService settings = mock(LlmSettingsService.class);
        when(settings.current()).thenReturn(
                new LlmSettings(baseUrl, "sk-test", "deepseek-chat", true));
        return new AskLlmClient(settings, mapper);
    }

    @Test
    void sendsToolsAndParsesStringArgumentsToolCall() throws Exception {
        String response = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":null,"
                + "\"tool_calls\":[{\"id\":\"call_1\",\"type\":\"function\",\"function\":{"
                + "\"name\":\"run_readonly_sql\",\"arguments\":\"{\\\"sql\\\":\\\"select 1\\\",\\\"final\\\":true}\"}}]}}]}";
        AtomicReference<String> request = new AtomicReference<>();
        AtomicInteger requests = new AtomicInteger();
        AskLlmClient client = clientFor(response, 200, request, requests);
        List<Map<String, Object>> messages = List.of(Map.of("role", "user", "content", "hi"));
        List<Map<String, Object>> tools = List.of(Map.of(
                "type", "function",
                "function", Map.of("name", "run_readonly_sql",
                        "description", "preview sql",
                        "parameters", Map.of("type", "object"))));

        AskLlmClient.ChatResult result = client.chat(messages, tools);

        assertEquals(1, result.toolCalls().size());
        assertEquals("call_1", result.toolCalls().get(0).id());
        assertEquals("run_readonly_sql", result.toolCalls().get(0).name());
        assertTrue(result.toolCalls().get(0).arguments().contains("final"));
        JsonNode sent = mapper.readTree(request.get());
        assertEquals("deepseek-chat", sent.path("model").asText());
        assertEquals("auto", sent.path("tool_choice").asText());
        assertEquals("run_readonly_sql", sent.path("tools").path(0).path("function").path("name").asText());
        assertEquals("hi", sent.path("messages").path(0).path("content").asText());
        assertEquals(1, requests.get());
        assertEquals("assistant", result.assistantMessage().get("role"));
    }

    @Test
    void parsesObjectArgumentsToolCall() throws Exception {
        String response = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"\","
                + "\"tool_calls\":[{\"id\":\"call_obj\",\"type\":\"function\",\"function\":{"
                + "\"name\":\"get_published_metric\",\"arguments\":{\"metric_id\":\"mrp_accuracy\"}}}]}}]}";
        AskLlmClient client = clientFor(response, 200, new AtomicReference<>(), new AtomicInteger());

        AskLlmClient.ChatResult result = client.chat(
                List.of(Map.of("role", "user", "content", "hi")), List.of());

        assertEquals("get_published_metric", result.toolCalls().get(0).name());
        assertTrue(result.toolCalls().get(0).arguments().contains("mrp_accuracy"));
    }

    @Test
    void forcedToolChoiceIsSentWhenRequested() throws Exception {
        AtomicReference<String> request = new AtomicReference<>();
        AskLlmClient client = clientFor("{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"\"}}]}",
                200, request, new AtomicInteger());
        List<Map<String, Object>> tools = List.of(Map.of(
                "type", "function",
                "function", Map.of("name", "respond", "description", "respond",
                        "parameters", Map.of("type", "object"))));

        client.chat(List.of(Map.of("role", "user", "content", "hi")), tools, "required");

        JsonNode sent = mapper.readTree(request.get());
        assertEquals("required", sent.path("tool_choice").asText());
        assertEquals("respond", sent.path("tools").path(0).path("function").path("name").asText());
    }

    @Test
    void retriesServerErrorOnceThenThrowsTypedException() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        AskLlmClient client = clientFor("{\"error\":\"boom\"}", 500,
                new AtomicReference<>(), requests);

        AskLlmClient.LlmCallException error = assertThrows(AskLlmClient.LlmCallException.class,
                () -> client.chat(List.of(Map.of("role", "user", "content", "hi")), List.of()));

        assertEquals(500, error.status());
        assertTrue(error.retryable());
        assertTrue(error.getMessage().contains("500"));
        assertEquals(2, requests.get());
    }

    @Test
    void missingChoicesMessageBecomesTypedException() throws Exception {
        AskLlmClient client = clientFor("{\"choices\":[]}", 200,
                new AtomicReference<>(), new AtomicInteger());
        assertThrows(AskLlmClient.LlmCallException.class,
                () -> client.chat(List.of(Map.of("role", "user", "content", "hi")), List.of()));
    }
}
