package com.reportstudio.ask;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public class LlmSettingsStore {
    private final JdbcTemplate jdbc;

    public LlmSettingsStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<StoredLlmSettings> find() {
        List<StoredLlmSettings> rows = jdbc.query(
                "select base_url, api_key_enc, model from rs_llm_config where id = 1",
                (rs, row) -> new StoredLlmSettings(
                        rs.getString("base_url"),
                        rs.getString("api_key_enc"),
                        rs.getString("model")));
        return rows.stream().findFirst();
    }

    public void save(String baseUrl, String apiKeyEnc, String model) {
        int updated = jdbc.update(
                "update rs_llm_config set base_url = ?, api_key_enc = ?, model = ?, updated_at = CURRENT_TIMESTAMP where id = 1",
                baseUrl, apiKeyEnc, model);
        if (updated == 0) {
            jdbc.update(
                    "insert into rs_llm_config (id, base_url, api_key_enc, model) values (1, ?, ?, ?)",
                    baseUrl, apiKeyEnc, model);
        }
    }

    public record StoredLlmSettings(String baseUrl, String apiKeyEnc, String model) {
    }
}
