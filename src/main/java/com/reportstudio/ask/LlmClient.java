package com.reportstudio.ask;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
public class LlmClient {
    private final LlmSettingsService settings;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();

    public LlmClient(LlmSettingsService settings, ObjectMapper mapper) {
        this.settings = settings;
        this.mapper = mapper;
    }

    public boolean enabled() {
        return settings.current().enabled();
    }

    public String complete(String system, String user) {
        try {
            return complete(settings.current(), system, user);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    public Map<String, Object> test(LlmSettings config) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (config == null || !config.enabled()) {
            out.put("ok", false);
            out.put("message", "请先填写 Base URL 和 API Key");
            return out;
        }
        try {
            String content = complete(config, "你是连通性检查助手，只回复 OK。", "请回复 OK");
            if (content == null || content.isBlank()) {
                out.put("ok", false);
                out.put("message", "模型没有返回有效结果，请检查 Base URL、API Key 和模型名");
                return out;
            }
            out.put("ok", true);
            out.put("message", "已连通 " + config.model());
            return out;
        } catch (IllegalArgumentException ex) {
            out.put("ok", false);
            out.put("message", ex.getMessage());
            return out;
        }
    }

    private String complete(LlmSettings config, String system, String user) {
        if (config == null || !config.enabled()) {
            return null;
        }
        try {
            String baseUrl = config.baseUrl();
            String endpoint = baseUrl.endsWith("/") ? baseUrl + "chat/completions" : baseUrl + "/chat/completions";
            Map<String, Object> body = Map.of(
                    "model", config.model(),
                    "temperature", 0,
                    "messages", List.of(
                            Map.of("role", "system", "content", system),
                            Map.of("role", "user", "content", user)
                    )
            );
            HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(60))
                    .header("Authorization", "Bearer " + config.apiKey())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalArgumentException("模型接口返回 " + response.statusCode());
            }
            JsonNode root = mapper.readTree(response.body());
            return root.path("choices").path(0).path("message").path("content").asText(null);
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalArgumentException("连接模型失败：" + ex.getMessage());
        }
    }
}
