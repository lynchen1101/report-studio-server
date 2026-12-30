package com.reportstudio.ask;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

@Component
public class SemanticCatalog {
    public record Example(String id, String question, Map<String, Object> semanticQuery) {
    }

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
            List<String> sampleQuestions,
            String compileStrategy,
            String compileSql,
            String latestPeriodSql,
            List<Example> examples
    ) {
    }

    private final ObjectMapper mapper;
    private volatile JsonNode root;
    private volatile List<Metric> metrics;
    private volatile Map<String, Metric> byId;
    private volatile String version;
    private volatile Map<String, List<String>> glossaryMetricAliases = Map.of();
    private volatile Map<String, List<String>> glossaryDimensionAliases = Map.of();
    private volatile Map<String, List<String>> glossaryBoundTerms = Map.of();

    public SemanticCatalog(ObjectMapper mapper) {
        this.mapper = mapper;
        try (InputStream in = new ClassPathResource("ask-data/catalog.json").getInputStream()) {
            JsonNode loaded = mapper.readTree(in);
            replace(loaded, loaded.path("version").asText("2.0.0"));
        } catch (Exception ex) {
            throw new IllegalStateException("无法加载语义层 catalog.json", ex);
        }
    }

    public synchronized void replace(JsonNode nextRoot, String nextVersion) {
        List<Metric> loaded = new ArrayList<>();
        Map<String, Metric> index = new LinkedHashMap<>();
        for (JsonNode node : nextRoot.path("metrics")) {
            Metric metric = readMetric(node);
            loaded.add(metric);
            index.put(metric.id(), metric);
        }
        this.root = nextRoot;
        this.metrics = List.copyOf(loaded);
        this.byId = Map.copyOf(index);
        this.version = nextVersion == null || nextVersion.isBlank()
                ? nextRoot.path("version").asText("2.0.0")
                : nextVersion;
        this.glossaryMetricAliases = aliasMap(nextRoot.path("glossary").path("aliases").path("metrics"));
        this.glossaryDimensionAliases = aliasMap(nextRoot.path("glossary").path("aliases").path("dimensions"));
        Map<String, List<String>> terms = new LinkedHashMap<>();
        for (JsonNode term : nextRoot.path("glossary").path("terms")) {
            String name = text(term, "term");
            if (name.isBlank()) {
                continue;
            }
            LinkedHashSet<String> targets = new LinkedHashSet<>();
            String target = text(term, "metricId");
            if (!target.isBlank()) {
                targets.add(target);
            }
            targets.addAll(strings(term.path("metricIds")));
            for (String metricId : targets) {
                terms.computeIfAbsent(metricId, ignored -> new ArrayList<>()).add(name);
            }
        }
        Map<String, List<String>> immutableTerms = new LinkedHashMap<>();
        terms.forEach((key, value) -> immutableTerms.put(key, List.copyOf(value)));
        this.glossaryBoundTerms = Map.copyOf(immutableTerms);
    }

    public SemanticCatalog overlay(Metric metric) {
        ObjectNode copy = root.deepCopy();
        ArrayNode metricsNode = copy.withArray("metrics");
        boolean replaced = false;
        for (int i = 0; i < metricsNode.size(); i++) {
            if (metric.id().equals(metricsNode.get(i).path("id").asText())) {
                metricsNode.set(i, mapper.valueToTree(toDefinition(metric)));
                replaced = true;
                break;
            }
        }
        if (!replaced) {
            metricsNode.add(mapper.valueToTree(toDefinition(metric)));
        }
        SemanticCatalog view = new SemanticCatalog(mapper);
        view.replace(copy, version);
        return view;
    }

    public List<Metric> metrics() {
        return metrics;
    }

    /**
     * 指标别名 + 业务语义别名。确定性匹配与 LLM 提示应使用这个合并结果。
     */
    public List<String> metricAliases(String metricId) {
        Metric metric = byId.get(metricId);
        if (metric == null) {
            return List.of();
        }
        LinkedHashSet<String> merged = new LinkedHashSet<>(metric.aliases());
        for (String alias : glossaryMetricAliases.getOrDefault(metricId, List.of())) {
            if (alias != null && !alias.isBlank()) {
                merged.add(alias);
            }
        }
        return new ArrayList<>(merged);
    }

    public Map<String, List<String>> dimensionAliases() {
        return glossaryDimensionAliases;
    }

    private static Map<String, List<String>> aliasMap(JsonNode node) {
        if (node == null || !node.isObject()) {
            return Map.of();
        }
        Map<String, List<String>> out = new LinkedHashMap<>();
        node.fields().forEachRemaining(entry -> {
            List<String> values = new ArrayList<>();
            for (String value : strings(entry.getValue())) {
                if (value != null && !value.isBlank() && !values.contains(value)) {
                    values.add(value);
                }
            }
            if (!values.isEmpty()) {
                out.put(entry.getKey(), List.copyOf(values));
            }
        });
        return Map.copyOf(out);
    }

    public Optional<Metric> find(String id) {
        return Optional.ofNullable(byId.get(id));
    }

    public Metric require(String id) {
        Metric metric = byId.get(id);
        if (metric == null) {
            throw new IllegalArgumentException("语义层没有指标：" + id);
        }
        return metric;
    }

    public String version() {
        return version;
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
        for (String alias : metricAliases(metric.id())) {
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
        for (String term : glossaryBoundTerms.getOrDefault(metric.id(), List.of())) {
            String bound = term.toLowerCase(Locale.ROOT);
            if (!bound.isBlank() && q.contains(bound)) {
                best = Math.max(best, 24 + bound.length() * 3);
            }
        }
        if (metric.certified()) {
            best += best > 0 ? 3 : 0;
        }
        return best;
    }

    public Map<String, Object> overview() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("version", version);
        out.put("description", root.path("description").asText());
        out.put("defaultTenant", defaultTenant());
        out.put("defaultDatasourceId", defaultDatasourceId());
        out.put("metrics", metrics);
        out.put("glossary", glossaryTerms());
        out.put("metadata", root.path("metadata"));
        return out;
    }

    public JsonNode glossaryTerms() {
        JsonNode glossary = root.path("glossary");
        return glossary.isArray() ? glossary : glossary.path("terms");
    }

    public String exampleId(String metricId, String question) {
        Metric metric = byId.get(metricId);
        if (metric == null || question == null) {
            return null;
        }
        String trimmed = question.trim();
        for (Example example : metric.examples()) {
            if (trimmed.equals(example.question())) {
                return example.id();
            }
        }
        return metric.examples().isEmpty() ? null : metric.examples().get(0).id();
    }

    public JsonNode glossary() {
        return root.path("glossary");
    }

    public JsonNode root() {
        return root;
    }

    public static Metric readMetric(JsonNode node) {
        List<String> samples = strings(node.path("sampleQuestions"));
        List<Example> examples = readExamples(node, text(node, "id"), samples);
        if (samples.isEmpty()) {
            samples = examples.stream().map(Example::question).toList();
        }
        String strategy = text(node, "compileStrategy");
        if (strategy.isBlank()) {
            strategy = defaultStrategy(text(node, "id"));
        }
        return new Metric(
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
                samples,
                strategy,
                text(node, "compileSql"),
                text(node, "latestPeriodSql"),
                examples
        );
    }

    public static Map<String, Object> toDefinition(Metric metric) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", metric.id());
        out.put("title", metric.title());
        out.put("domain", metric.domain());
        out.put("certified", metric.certified());
        out.put("reportId", metric.reportId());
        out.put("reportName", metric.reportName());
        out.put("datasetId", metric.datasetId());
        out.put("datasetName", metric.datasetName());
        out.put("schema", metric.schema());
        out.put("table", metric.table());
        out.put("aliases", metric.aliases());
        out.put("formula", metric.formula());
        out.put("unit", metric.unit());
        out.put("periodKind", metric.periodKind());
        out.put("sampleQuestions", metric.sampleQuestions());
        out.put("compileStrategy", metric.compileStrategy());
        out.put("compileSql", metric.compileSql());
        out.put("latestPeriodSql", metric.latestPeriodSql());
        List<Map<String, Object>> examples = new ArrayList<>();
        for (Example example : metric.examples()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", example.id());
            item.put("question", example.question());
            item.put("semanticQuery", example.semanticQuery());
            examples.add(item);
        }
        out.put("examples", examples);
        return out;
    }

    public static String defaultStrategy(String metricId) {
        return "plan_wave_rate".equals(metricId) || "demand_fulfill_rate".equals(metricId)
                ? "sql_then_compute"
                : "sql";
    }

    private static List<Example> readExamples(JsonNode node, String metricId, List<String> samples) {
        List<Example> examples = new ArrayList<>();
        JsonNode raw = node.path("examples");
        if (raw.isArray() && raw.size() > 0) {
            int index = 1;
            for (JsonNode item : raw) {
                String question = text(item, "question");
                String id = text(item, "id");
                if (id.isBlank()) {
                    id = metricId + ".q" + index;
                }
                Map<String, Object> query = new LinkedHashMap<>();
                if (item.path("semanticQuery").isObject()) {
                    item.path("semanticQuery").fields().forEachRemaining(entry ->
                            query.put(entry.getKey(), jsonValue(entry.getValue())));
                }
                if (!query.containsKey("metric")) {
                    query.put("metric", metricId);
                }
                examples.add(new Example(id, question, query));
                index++;
            }
            return examples;
        }
        int index = 1;
        for (String question : samples) {
            examples.add(new Example(metricId + ".q" + index, question, defaultQuery(metricId, question)));
            index++;
        }
        return examples;
    }

    static Map<String, Object> defaultQuery(String metricId, String question) {
        Map<String, Object> query = new LinkedHashMap<>();
        query.put("metric", metricId);
        Map<String, Object> time = new LinkedHashMap<>();
        if (question != null && (question.contains("本期") || question.contains("当前") || question.contains("最新"))) {
            time.put("type", "current_period");
        } else if (question != null && (question.contains("本月") || question.contains("12月"))) {
            time.put("type", "current_month");
        } else {
            time.put("type", "date_range");
        }
        query.put("time", time);
        query.put("dimensions", List.of());
        query.put("filters", Map.of());
        return query;
    }

    private static Object jsonValue(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isBoolean()) {
            return node.asBoolean();
        }
        if (node.isNumber()) {
            return node.numberValue();
        }
        if (node.isArray()) {
            List<Object> values = new ArrayList<>();
            node.forEach(item -> values.add(jsonValue(item)));
            return values;
        }
        if (node.isObject()) {
            Map<String, Object> values = new LinkedHashMap<>();
            node.fields().forEachRemaining(entry -> values.put(entry.getKey(), jsonValue(entry.getValue())));
            return values;
        }
        return node.asText();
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
