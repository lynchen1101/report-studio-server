package com.reportstudio.ask;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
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
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(agentUrl + "/ask"))
                    .timeout(Duration.ofSeconds(180))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(payload), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() >= 400) {
                throw new IllegalStateException("问数 Agent 返回 " + response.statusCode());
            }
            return mapper.readValue(response.body(), new TypeReference<>() {
            });
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("问数 Agent 调用被中断", ex);
        } catch (Exception ex) {
            throw new IllegalStateException("问数 Agent 调用失败：" + ex.getMessage(), ex);
        }
    }
}
