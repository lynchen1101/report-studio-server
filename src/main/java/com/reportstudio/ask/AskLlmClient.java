package com.reportstudio.ask;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OpenAI 兼容的 chat/completions 工具调用客户端，仅供 Java 问数引擎使用。
 *
 * <p>与 {@link LlmClient#complete(String, String)} 不同：这里保留 tool_calls 和
 * assistant 原始消息，并把失败以异常交给循环处理，而不是静默吞掉。</p>
 */
@Component
public class AskLlmClient {
    private final LlmSettingsService settings;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(8))
            .build();

    public AskLlmClient(LlmSettingsService settings, ObjectMapper mapper) {
        this.settings = settings;
        this.mapper = mapper;
    }

    public boolean enabled() {
        LlmSettings current = settings.current();
        return current != null && current.enabled();
    }

    public ChatResult chat(List<Map<String, Object>> messages, List<Map<String, Object>> tools) {
        return chat(messages, tools, "auto");
    }

    public ChatResult chat(List<Map<String, Object>> messages, List<Map<String, Object>> tools, String toolChoice) {
        LlmSettings config = settings.current();
        if (config == null || !config.enabled()) {
            throw new LlmCallException("LLM 未配置", 0, false);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", config.model());
        body.put("temperature", 0);
        body.put("messages", messages);
        if (tools != null && !tools.isEmpty()) {
            body.put("tools", tools);
            body.put("tool_choice", toolChoice == null || toolChoice.isBlank() ? "auto" : toolChoice);
        }

        HttpResponse<String> response = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                String endpoint = config.baseUrl().endsWith("/")
                        ? config.baseUrl() + "chat/completions"
                        : config.baseUrl() + "/chat/completions";
                HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint))
                        .timeout(Duration.ofSeconds(45))
                        .header("Authorization", "Bearer " + config.apiKey())
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                mapper.writeValueAsString(body), StandardCharsets.UTF_8))
                        .build();
                response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new LlmCallException("模型调用被中断", 0, false);
            } catch (Exception ex) {
                if (attempt == 0) {
                    continue;
                }
                throw new LlmCallException("连接模型失败：" + messageOf(ex), 0, true);
            }
            int status = response.statusCode();
            if (status >= 200 && status < 300) {
                break;
            }
            boolean retryable = status == 429 || status >= 500;
            if (retryable && attempt == 0) {
                continue;
            }
            throw new LlmCallException(
                    "模型接口返回 " + status + "：" + snippet(response.body()), status, retryable);
        }
        if (response == null) {
            throw new LlmCallException("模型无响应", 0, true);
        }
        try {
            JsonNode root = mapper.readTree(response.body());
            JsonNode message = root.path("choices").path(0).path("message");
            if (message.isMissingNode() || !message.isObject()) {
                throw new LlmCallException("模型响应缺少 choices[0].message", 0, false);
            }
            String content = message.hasNonNull("content")
                    ? message.path("content").asText("")
                    : "";
            List<ToolCall> calls = new ArrayList<>();
            JsonNode rawCalls = message.path("tool_calls");
            if (rawCalls.isArray()) {
                for (int i = 0; i < rawCalls.size(); i++) {
                    JsonNode call = rawCalls.get(i);
                    JsonNode function = call.path("function");
                    String name = function.path("name").asText("");
                    JsonNode rawArguments = function.path("arguments");
                    String arguments;
                    if (rawArguments.isMissingNode() || rawArguments.isNull()) {
                        arguments = "{}";
                    } else if (rawArguments.isTextual()) {
                        arguments = rawArguments.asText("");
                    } else {
                        arguments = mapper.writeValueAsString(rawArguments);
                    }
                    String id = call.path("id").asText("");
                    if (id.isBlank()) {
                        id = "call_" + i;
                    }
                    if (!name.isBlank()) {
                        calls.add(new ToolCall(id, name, arguments));
                    }
                }
            }
            Map<String, Object> assistant = mapper.convertValue(
                    message, new TypeReference<LinkedHashMap<String, Object>>() {
                    });
            return new ChatResult(content, List.copyOf(calls), assistant);
        } catch (LlmCallException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new LlmCallException("模型响应无法解析：" + messageOf(ex), 0, false);
        }
    }

    private static String messageOf(Throwable ex) {
        return ex.getMessage() == null || ex.getMessage().isBlank()
                ? ex.getClass().getSimpleName() : ex.getMessage();
    }

    private static String snippet(String body) {
        if (body == null) {
            return "";
        }
        String compact = body.replace('\n', ' ').trim();
        return compact.length() > 240 ? compact.substring(0, 240) + "..." : compact;
    }

    public record ChatResult(String content, List<ToolCall> toolCalls,
                             Map<String, Object> assistantMessage) {
    }

    public record ToolCall(String id, String name, String arguments) {
    }

    public static final class LlmCallException extends RuntimeException {
        private final int status;
        private final boolean retryable;

        public LlmCallException(String message, int status, boolean retryable) {
            super(message);
            this.status = status;
            this.retryable = retryable;
        }

        public int status() {
            return status;
        }

        public boolean retryable() {
            return retryable;
        }
    }
}
