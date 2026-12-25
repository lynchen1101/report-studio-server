package com.reportstudio.ask;

import com.reportstudio.crypto.PasswordCipher;
import com.reportstudio.security.OutboundPolicy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

@Service
public class LlmSettingsService {
    private final LlmSettingsStore store;
    private final PasswordCipher cipher;
    private final OutboundPolicy outboundPolicy;
    private final String envBaseUrl;
    private final String envApiKey;
    private final String envModel;

    public LlmSettingsService(LlmSettingsStore store,
                              PasswordCipher cipher,
                              OutboundPolicy outboundPolicy,
                              @Value("${report-studio.ask.llm-base-url:}") String envBaseUrl,
                              @Value("${report-studio.ask.llm-api-key:}") String envApiKey,
                              @Value("${report-studio.ask.llm-model:deepseek-chat}") String envModel) {
        this.store = store;
        this.cipher = cipher;
        this.outboundPolicy = outboundPolicy;
        this.envBaseUrl = trim(envBaseUrl);
        this.envApiKey = trim(envApiKey);
        this.envModel = trim(envModel).isBlank() ? "deepseek-chat" : trim(envModel);
    }

    public LlmSettings current() {
        return store.find().map(this::fromStore).orElseGet(this::fromEnv);
    }

    public Map<String, Object> view() {
        LlmSettings settings = current();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("baseUrl", settings.baseUrl());
        out.put("model", settings.model());
        out.put("apiKeySet", settings.apiKey() != null && !settings.apiKey().isBlank());
        out.put("enabled", settings.enabled());
        out.put("saved", settings.saved());
        return out;
    }

    public Map<String, Object> runtime() {
        LlmSettings settings = current();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("baseUrl", settings.baseUrl());
        out.put("apiKey", settings.apiKey());
        out.put("model", settings.model());
        out.put("enabled", settings.enabled());
        return out;
    }

    public Map<String, Object> save(Map<String, Object> request) {
        String baseUrl = requireUrl(text(request.get("baseUrl")));
        outboundPolicy.requireHttpUrlAllowed(baseUrl);
        String model = text(request.get("model"));
        if (model.isBlank()) {
            throw new IllegalArgumentException("模型名不能为空");
        }
        String apiKey = text(request.get("apiKey"));
        String existing = current().apiKey();
        if (apiKey.isBlank()) {
            if (existing == null || existing.isBlank()) {
                throw new IllegalArgumentException("API Key 不能为空");
            }
            apiKey = existing;
        }
        store.save(baseUrl, cipher.encrypt(apiKey), model);
        return view();
    }

    public LlmSettings resolve(Map<String, Object> request) {
        LlmSettings current = current();
        if (request == null || request.isEmpty()) {
            return current;
        }
        String baseUrl = text(request.get("baseUrl"));
        String model = text(request.get("model"));
        String apiKey = text(request.get("apiKey"));
        String resolvedBase = current.baseUrl();
        if (!baseUrl.isBlank()) {
            resolvedBase = requireUrl(baseUrl);
            outboundPolicy.requireHttpUrlAllowed(resolvedBase);
        }
        return new LlmSettings(
                resolvedBase,
                apiKey.isBlank() ? current.apiKey() : apiKey,
                model.isBlank() ? current.model() : model,
                current.saved());
    }

    private LlmSettings fromStore(LlmSettingsStore.StoredLlmSettings stored) {
        String key = "";
        if (stored.apiKeyEnc() != null && !stored.apiKeyEnc().isBlank()) {
            try {
                key = cipher.decrypt(stored.apiKeyEnc());
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException("大模型 API Key 无法解密");
            }
        }
        String model = trim(stored.model());
        return new LlmSettings(trim(stored.baseUrl()), key, model.isBlank() ? "deepseek-chat" : model, true);
    }

    private LlmSettings fromEnv() {
        return new LlmSettings(envBaseUrl, envApiKey, envModel, false);
    }

    private static String requireUrl(String value) {
        String url = trim(value);
        if (url.isBlank()) {
            throw new IllegalArgumentException("Base URL 不能为空");
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            throw new IllegalArgumentException("Base URL 需以 http:// 或 https:// 开头");
        }
        return url.replaceAll("/$", "");
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }
}
