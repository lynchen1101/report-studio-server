package com.reportstudio.ask;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Repository
public class SemanticStore {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public SemanticStore(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public boolean hasRelease() {
        Integer count = jdbc.queryForObject("select count(*) from rs_semantic_release", Integer.class);
        return count != null && count > 0;
    }

    public Optional<String> currentVersion() {
        List<String> versions = jdbc.query(
                "select version from rs_semantic_release where current_flag = true",
                (rs, row) -> rs.getString("version"));
        return versions.stream().findFirst();
    }

    public List<Map<String, Object>> listMetrics() {
        return jdbc.query("""
                select id, title, domain, status, certified, published_version, ever_published, updated_at
                from rs_semantic_metric
                order by domain, title
                """, (rs, row) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", rs.getString("id"));
            item.put("title", rs.getString("title"));
            item.put("domain", rs.getString("domain"));
            item.put("status", rs.getString("status"));
            item.put("certified", rs.getBoolean("certified"));
            item.put("publishedVersion", rs.getString("published_version"));
            item.put("everPublished", rs.getBoolean("ever_published"));
            item.put("updatedAt", timestamp(rs.getTimestamp("updated_at")));
            return item;
        });
    }

    public Optional<Map<String, Object>> findMetric(String id) {
        List<Map<String, Object>> rows = jdbc.query("""
                select id, title, domain, status, certified, published_version, ever_published, updated_at
                from rs_semantic_metric where id = ?
                """, (rs, row) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", rs.getString("id"));
            item.put("title", rs.getString("title"));
            item.put("domain", rs.getString("domain"));
            item.put("status", rs.getString("status"));
            item.put("certified", rs.getBoolean("certified"));
            item.put("publishedVersion", rs.getString("published_version"));
            item.put("everPublished", rs.getBoolean("ever_published"));
            item.put("updatedAt", timestamp(rs.getTimestamp("updated_at")));
            return item;
        }, id);
        return rows.stream().findFirst();
    }

    public Optional<JsonNode> draft(String metricId) {
        List<String> rows = jdbc.query(
                "select definition_json from rs_semantic_metric_draft where metric_id = ?",
                (rs, row) -> rs.getString("definition_json"),
                metricId);
        return rows.stream().findFirst().map(this::read);
    }

    public Optional<JsonNode> publishedDefinition(String metricId) {
        Optional<String> version = currentVersion();
        if (version.isEmpty()) {
            return Optional.empty();
        }
        List<String> rows = jdbc.query(
                "select definition_json from rs_semantic_release_item where version = ? and metric_id = ?",
                (rs, row) -> rs.getString("definition_json"),
                version.get(), metricId);
        return rows.stream().findFirst().map(this::read);
    }

    public List<JsonNode> publishedDefinitions() {
        Optional<String> version = currentVersion();
        if (version.isEmpty()) {
            return List.of();
        }
        return jdbc.query(
                "select definition_json from rs_semantic_release_item where version = ? order by metric_id",
                (rs, row) -> read(rs.getString("definition_json")),
                version.get());
    }

    public JsonNode publishedGlossary() {
        return glossaryOf(currentVersion().orElse(null));
    }

    public JsonNode glossaryOf(String version) {
        if (version == null || version.isBlank()) {
            return mapper.createArrayNode();
        }
        List<String> rows = jdbc.query(
                "select glossary_json from rs_semantic_release where version = ?",
                (rs, row) -> rs.getString("glossary_json"),
                version);
        return rows.isEmpty() ? mapper.createArrayNode() : read(rows.get(0));
    }

    public JsonNode publishedMetadata() {
        return metadataOf(currentVersion().orElse(null));
    }

    public JsonNode metadataOf(String version) {
        if (version == null || version.isBlank()) {
            return mapper.createObjectNode();
        }
        List<String> rows = jdbc.query(
                "select metadata_json from rs_semantic_release where version = ?",
                (rs, row) -> rs.getString("metadata_json"),
                version);
        if (rows.isEmpty() || rows.get(0) == null || rows.get(0).isBlank()) {
            return mapper.createObjectNode();
        }
        return read(rows.get(0));
    }

    public Optional<JsonNode> document(String id) {
        List<String> rows = jdbc.query(
                "select glossary_json from rs_semantic_glossary where id = ?",
                (rs, row) -> rs.getString("glossary_json"),
                id);
        return rows.stream().findFirst().map(this::read);
    }

    public Optional<JsonNode> lastDefinition(String metricId) {
        List<String> rows = jdbc.query("""
                select i.definition_json
                from rs_semantic_release_item i
                join rs_semantic_release r on r.version = i.version
                where i.metric_id = ?
                order by r.published_at desc, r.version desc
                limit 1
                """, (rs, row) -> rs.getString("definition_json"), metricId);
        return rows.stream().findFirst().map(this::read);
    }

    public List<JsonNode> definitionsOf(String version) {
        if (version == null || version.isBlank()) {
            return List.of();
        }
        return jdbc.query(
                "select definition_json from rs_semantic_release_item where version = ? order by metric_id",
                (rs, row) -> read(rs.getString("definition_json")),
                version);
    }

    public Optional<JsonNode> definitionOf(String version, String metricId) {
        if (version == null || version.isBlank()) {
            return Optional.empty();
        }
        List<String> rows = jdbc.query(
                "select definition_json from rs_semantic_release_item where version = ? and metric_id = ?",
                (rs, row) -> rs.getString("definition_json"),
                version, metricId);
        return rows.stream().findFirst().map(this::read);
    }

    public void upsertMetric(String id, String title, String domain, String status, boolean certified,
                             String publishedVersion, boolean everPublished) {
        int updated = jdbc.update("""
                update rs_semantic_metric
                set title = ?, domain = ?, status = ?, certified = ?, published_version = ?, ever_published = ?, updated_at = ?
                where id = ?
                """, title, domain, status, certified, publishedVersion, everPublished, Timestamp.from(Instant.now()), id);
        if (updated == 0) {
            jdbc.update("""
                    insert into rs_semantic_metric
                    (id, title, domain, status, certified, published_version, ever_published, updated_at)
                    values (?, ?, ?, ?, ?, ?, ?, ?)
                    """, id, title, domain, status, certified, publishedVersion, everPublished, Timestamp.from(Instant.now()));
        }
    }

    public void saveDraft(String metricId, JsonNode definition) {
        String json = write(definition);
        int updated = jdbc.update("""
                update rs_semantic_metric_draft set definition_json = ?, updated_at = ? where metric_id = ?
                """, json, Timestamp.from(Instant.now()), metricId);
        if (updated == 0) {
            jdbc.update("""
                    insert into rs_semantic_metric_draft (metric_id, definition_json, updated_at) values (?, ?, ?)
                    """, metricId, json, Timestamp.from(Instant.now()));
        }
        replaceExamples(metricId, definition);
    }

    public void deleteDraft(String metricId) {
        jdbc.update("delete from rs_semantic_metric_draft where metric_id = ?", metricId);
    }

    public void deleteMetric(String metricId) {
        jdbc.update("delete from rs_semantic_example where metric_id = ?", metricId);
        jdbc.update("delete from rs_semantic_metric_draft where metric_id = ?", metricId);
        jdbc.update("delete from rs_semantic_metric where id = ?", metricId);
    }

    public void insertRelease(String version, String summary, String publisher, JsonNode glossary, boolean current) {
        insertRelease(version, summary, publisher, glossary, mapper.createObjectNode(), current);
    }

    public void insertRelease(String version, String summary, String publisher, JsonNode glossary, JsonNode metadata, boolean current) {
        if (current) {
            jdbc.update("update rs_semantic_release set current_flag = false");
        }
        jdbc.update("""
                insert into rs_semantic_release (version, summary, publisher, glossary_json, metadata_json, published_at, current_flag)
                values (?, ?, ?, ?, ?, ?, ?)
                """, version, summary, publisher, write(glossary), write(metadata == null ? mapper.createObjectNode() : metadata),
                Timestamp.from(Instant.now()), current);
    }

    public void insertReleaseItem(String version, String metricId, JsonNode definition) {
        jdbc.update("""
                insert into rs_semantic_release_item (version, metric_id, definition_json) values (?, ?, ?)
                """, version, metricId, write(definition));
    }

    public List<Map<String, Object>> listReleases() {
        return jdbc.query("""
                select version, summary, publisher, published_at, current_flag
                from rs_semantic_release
                order by published_at desc, version desc
                """, (rs, row) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("version", rs.getString("version"));
            item.put("summary", rs.getString("summary"));
            item.put("publisher", rs.getString("publisher"));
            item.put("publishedAt", timestamp(rs.getTimestamp("published_at")));
            item.put("current", rs.getBoolean("current_flag"));
            return item;
        });
    }

    public Optional<Map<String, Object>> findRelease(String version) {
        List<Map<String, Object>> rows = jdbc.query("""
                select version, summary, publisher, glossary_json, metadata_json, published_at, current_flag
                from rs_semantic_release where version = ?
                """, (rs, row) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("version", rs.getString("version"));
            item.put("summary", rs.getString("summary"));
            item.put("publisher", rs.getString("publisher"));
            item.put("glossary", read(rs.getString("glossary_json")));
            String metadata = rs.getString("metadata_json");
            item.put("metadata", metadata == null || metadata.isBlank() ? mapper.createObjectNode() : read(metadata));
            item.put("publishedAt", timestamp(rs.getTimestamp("published_at")));
            item.put("current", rs.getBoolean("current_flag"));
            return item;
        }, version);
        return rows.stream().findFirst();
    }

    public List<JsonNode> releaseItems(String version) {
        return jdbc.query(
                "select definition_json from rs_semantic_release_item where version = ? order by metric_id",
                (rs, row) -> read(rs.getString("definition_json")),
                version);
    }

    public void saveGlossary(String id, JsonNode glossary) {
        String json = write(glossary);
        int updated = jdbc.update(
                "update rs_semantic_glossary set glossary_json = ?, updated_at = ? where id = ?",
                json, Timestamp.from(Instant.now()), id);
        if (updated == 0) {
            jdbc.update("insert into rs_semantic_glossary (id, glossary_json, updated_at) values (?, ?, ?)",
                    id, json, Timestamp.from(Instant.now()));
        }
    }

    public void markCurrent(String version) {
        jdbc.update("update rs_semantic_release set current_flag = false");
        jdbc.update("update rs_semantic_release set current_flag = true where version = ?", version);
    }

    public List<String> metricIds() {
        return jdbc.query("select id from rs_semantic_metric", (rs, row) -> rs.getString("id"));
    }

    private void replaceExamples(String metricId, JsonNode definition) {
        jdbc.update("delete from rs_semantic_example where metric_id = ?", metricId);
        SemanticCatalog.Metric metric = SemanticCatalog.readMetric(definition);
        for (SemanticCatalog.Example example : metric.examples()) {
            jdbc.update("""
                    insert into rs_semantic_example (metric_id, example_id, question, semantic_query_json)
                    values (?, ?, ?, ?)
                    """, metricId, example.id(), example.question(), write(mapper.valueToTree(example.semanticQuery())));
        }
    }

    private JsonNode read(String json) {
        try {
            return mapper.readTree(json);
        } catch (Exception ex) {
            throw new IllegalStateException("语义定义无法解析", ex);
        }
    }

    private String write(JsonNode node) {
        try {
            return mapper.writeValueAsString(node);
        } catch (Exception ex) {
            throw new IllegalStateException("语义定义无法保存", ex);
        }
    }

    private static String timestamp(Timestamp value) {
        return value == null ? null : value.toInstant().toString();
    }
}
