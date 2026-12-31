package com.reportstudio.ask;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.reportstudio.observability.RequestContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
public class AskAgentClient {
    private final String agentUrl;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    public AskAgentClient(@Value("${report-studio.ask.agent-url:}") String agentUrl, ObjectMapper mapper) {
        this.agentUrl = agentUrl == null ? "" : agentUrl.trim().replaceAll("/$", "");
        this.mapper = mapper;
    }

    public boolean enabled() {
        return !agentUrl.isBlank();
    }

    public Map<String, Object> ask(String question, String semanticVersion) {
        return ask(new AskConversationService.Prepared(
                null, question, question, semanticVersion, List.of(),                 null, null, null, null, null
        ));
    }

    public Map<String, Object> ask(AskConversationService.Prepared prepared) {
        if (!enabled()) {
            throw new IllegalStateException("问数 Agent 未配置");
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("question", prepared.question());
            payload.put("originalQuestion", prepared.originalQuestion());
            if (prepared.semanticVersion() != null && !prepared.semanticVersion().isBlank()) {
                payload.put("semanticVersion", prepared.semanticVersion());
            }
            if (prepared.conversationId() != null) {
                payload.put("conversationId", prepared.conversationId());
            }
            if (prepared.history() != null && !prepared.history().isEmpty()) {
                payload.put("history", prepared.history());
            }
            if (prepared.selectedMetricId() != null && !prepared.selectedMetricId().isBlank()) {
                payload.put("selectedMetricId", prepared.selectedMetricId());
            }
            if (prepared.selectedTable() != null) {
                payload.put("selectedTable", prepared.selectedTable());
            }
            if (prepared.datasourceId() != null) {
                payload.put("datasourceId", prepared.datasourceId());
            }
            if (prepared.tenantId() != null && !prepared.tenantId().isBlank()) {
                payload.put("tenantId", prepared.tenantId());
            }
            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(agentUrl + "/ask"))
                    .timeout(Duration.ofSeconds(180))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(payload), StandardCharsets.UTF_8));
            String requestId = RequestContext.current();
            if (requestId != null && !requestId.isBlank()) {
                requestBuilder.header("X-Request-Id", requestId);
            }
            HttpRequest request = requestBuilder.build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() >= 400) {
                throw errorFromResponse(response.statusCode(), response.body(), mapper);
            }
            return mapper.readValue(response.body(), new TypeReference<>() {
            });
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("问数 Agent 调用被中断", ex);
        } catch (AgentCallException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("问数 Agent 调用失败：" + ex.getMessage(), ex);
        }
    }

    static AgentCallException errorFromResponse(int status, String body, ObjectMapper mapper) {
        String errorCode = "";
        String detail = "";
        String requestId = "";
        boolean retryable = false;
        try {
            JsonNode node = mapper.readTree(body == null ? "" : body);
            if (node != null && node.isObject()) {
                errorCode = node.path("errorCode").asText("");
                detail = node.path("detail").isTextual()
                        ? node.path("detail").asText("")
                        : node.path("message").asText("");
                retryable = node.path("retryable").asBoolean(false);
                requestId = node.path("requestId").asText("");
            }
        } catch (Exception ignored) {
            // Non-JSON error body: keep the HTTP status only.
        }
        StringBuilder message = new StringBuilder("问数 Agent 返回 ").append(status);
        if (!errorCode.isBlank()) {
            message.append("（").append(errorCode).append("）");
        }
        if (!detail.isBlank()) {
            message.append("：").append(detail);
        }
        return new AgentCallException(message.toString(), status, errorCode, retryable, requestId);
    }

    public static final class AgentCallException extends IllegalStateException {
        private final int status;
        private final String errorCode;
        private final boolean retryable;
        private final String requestId;

        AgentCallException(String message, int status, String errorCode, boolean retryable, String requestId) {
            super(message);
            this.status = status;
            this.errorCode = errorCode == null ? "" : errorCode;
            this.retryable = retryable;
            this.requestId = requestId == null ? "" : requestId;
        }

        public int status() {
            return status;
        }

        public String errorCode() {
            return errorCode;
        }

        public boolean retryable() {
            return retryable;
        }

        public String requestId() {
            return requestId;
        }
    }
}
