package com.reportstudio.ask;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Component
public class SemanticCatalog {
    public record Metric(
            String id,
            String title,
            String domain,
            boolean certified,
            Integer reportId,
            String reportName,
            Integer datasetId,
            String datasetName,
            String schema,
            String table,
            List<String> aliases,
            String formula,
            String unit,
            String periodKind,
            List<String> sampleQuestions
    ) {
    }

    private final JsonNode root;
    private final List<Metric> metrics;
    private final Map<String, Metric> byId;

    public SemanticCatalog(ObjectMapper mapper) {
        try (InputStream in = new ClassPathResource("ask-data/catalog.json").getInputStream()) {
            this.root = mapper.readTree(in);
        } catch (Exception ex) {
            throw new IllegalStateException("无法加载语义层 catalog.json", ex);
        }
        List<Metric> loaded = new ArrayList<>();
        Map<String, Metric> index = new LinkedHashMap<>();
        for (JsonNode node : root.path("metrics")) {
            Metric metric = new Metric(
                    text(node, "id"),
                    text(node, "title"),
                    text(node, "domain"),
                    node.path("certified").asBoolean(false),
                    node.hasNonNull("reportId") ? node.get("reportId").asInt() : null,
                    text(node, "reportName"),
                    node.hasNonNull("datasetId") ? node.get("datasetId").asInt() : null,
                    text(node, "datasetName"),
                    text(node, "schema"),
                    text(node, "table"),
                    strings(node.path("aliases")),
                    text(node, "formula"),
                    text(node, "unit"),
                    text(node, "periodKind"),
                    strings(node.path("sampleQuestions"))
            );
            loaded.add(metric);
            index.put(metric.id(), metric);
        }
        this.metrics = List.copyOf(loaded);
        this.byId = Map.copyOf(index);
    }

    public List<Metric> metrics() {
        return metrics;
    }

    public Metric require(String id) {
        Metric metric = byId.get(id);
        if (metric == null) {
            throw new IllegalArgumentException("语义层没有指标：" + id);
        }
        return metric;
    }

    public String defaultTenant() {
        return root.path("defaultTenant").asText("100008");
    }

    public long defaultDatasourceId() {
        return root.path("defaultDatasourceId").asLong(2);
    }

    public String defaultStartDate() {
        return root.path("defaultDateRange").path("start").asText("2026-10-01");
    }

    public String defaultEndDate() {
        return root.path("defaultDateRange").path("end").asText("2026-12-09");
    }

    public List<Metric> search(String query) {
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) {
            return metrics;
        }
        List<Metric> hits = new ArrayList<>();
        for (Metric metric : metrics) {
            if (score(metric, q) > 0) {
                hits.add(metric);
            }
        }
        hits.sort((a, b) -> Integer.compare(score(b, q), score(a, q)));
        return hits;
    }

    public int score(Metric metric, String query) {
        String q = query.toLowerCase(Locale.ROOT);
        int best = 0;
        if (metric.id().equalsIgnoreCase(q) || metric.title().equalsIgnoreCase(query)) {
            best = Math.max(best, 100);
        }
        if (metric.title().toLowerCase(Locale.ROOT).contains(q) || q.contains(metric.title().toLowerCase(Locale.ROOT))) {
            best = Math.max(best, 40 + metric.title().length());
        }
        for (String alias : metric.aliases()) {
            String a = alias.toLowerCase(Locale.ROOT);
            if (a.isBlank()) {
                continue;
            }
            if (q.contains(a)) {
                best = Math.max(best, 20 + a.length() * 3);
            } else if (q.length() >= 2 && a.contains(q)) {
                best = Math.max(best, 12 + q.length());
            }
        }
        if (metric.certified()) {
            best += best > 0 ? 3 : 0;
        }
        return best;
    }

    public Map<String, Object> overview() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("version", root.path("version").asText());
        out.put("description", root.path("description").asText());
        out.put("defaultTenant", defaultTenant());
        out.put("metrics", metrics);
        out.put("glossary", root.path("glossary"));
        return out;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? "" : value.asText("");
    }

    private static List<String> strings(JsonNode node) {
        List<String> values = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(item -> values.add(item.asText()));
        }
        return values;
    }
}
