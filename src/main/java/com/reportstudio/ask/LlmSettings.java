package com.reportstudio.ask;

public record LlmSettings(String baseUrl, String apiKey, String model, boolean saved) {
    public boolean enabled() {
        return baseUrl != null && !baseUrl.isBlank() && apiKey != null && !apiKey.isBlank();
    }
}
