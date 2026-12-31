package com.reportstudio.ask;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.reportstudio.sql.SqlGuard;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

@Service
public class SemanticAdminService {
    private static final Pattern METRIC_ID = Pattern.compile("^[a-z][a-z0-9_]{1,62}$");
    private static final String INITIAL_VERSION = "3.0.0";

    private final SemanticStore store;
    private final SemanticCatalog catalog;
    private final AskDataService askData;
    private final ObjectMapper mapper;
    private final Map<String, SemanticCatalog> catalogCache = new ConcurrentHashMap<>();

    public SemanticAdminService(SemanticStore store, SemanticCatalog catalog, AskDataService askData, ObjectMapper mapper) {
        this.store = store;
        this.catalog = catalog;
        this.askData = askData;
        this.mapper = mapper;
    }

    @Transactional
    public void importIfEmpty() {
        if (store.hasRelease()) {
            reloadPublished();
            return;
        }
        JsonNode source;
        try (InputStream in = new ClassPathResource("ask-data/catalog.json").getInputStream()) {
            source = mapper.readTree(in);
        } catch (Exception ex) {
            throw new IllegalStateException("无法导入语义层 catalog.json", ex);
        }
        List<JsonNode> imported = new ArrayList<>();
        source.path("metrics").forEach(imported::add);
        JsonNode glossary = SemanticDocuments.normalizeGlossary(mapper, source.path("glossary"), imported);
        JsonNode metadata = SemanticDocuments.normalizeMetadata(mapper, source, imported);
        store.insertRelease(INITIAL_VERSION, "从现有认证口径导入 15 个指标", "system", glossary, metadata, true);
        store.saveGlossary("published", glossary);
        store.saveGlossary("metadata-published", metadata);
        for (JsonNode node : source.path("metrics")) {
            ObjectNode definition = enrich(node);
            SemanticCatalog.Metric metric = SemanticCatalog.readMetric(definition);
            store.upsertMetric(metric.id(), metric.title(), metric.domain(), "published", metric.certified(),
                    INITIAL_VERSION, true);
            store.insertReleaseItem(INITIAL_VERSION, metric.id(), definition);
            store.saveDraft(metric.id(), definition);
            store.deleteDraft(metric.id());
        }
        reloadPublished();
    }

    public void reloadPublished() {
        catalogCache.clear();
        String version = store.currentVersion().orElse(INITIAL_VERSION);
        SemanticCatalog view = catalogFor(version);
        if (view.metrics().isEmpty()) {
            return;
        }
        catalog.replace(view.root(), version);
        ensureDraftDocuments();
    }

    public SemanticCatalog catalogFor(String version) {
        String resolved = version == null || version.isBlank()
                ? store.currentVersion().orElse(INITIAL_VERSION)
                : version;
        SemanticCatalog cached = catalogCache.get(resolved);
        if (cached != null) {
            return cached;
        }
        store.findRelease(resolved).orElseThrow(() -> new NoSuchElementException("发布版本不存在：" + resolved));
        List<JsonNode> definitions = store.definitionsOf(resolved);
        ObjectNode root = mapper.createObjectNode();
        root.put("version", resolved);
        root.put("description", "Report Studio 已发布语义层");
        JsonNode metadata = SemanticDocuments.normalizeMetadata(mapper, store.metadataOf(resolved), definitions);
        root.put("defaultTenant", metadata.path("defaultTenant").asText("100008"));
        root.put("defaultDatasourceId", metadata.path("defaultDatasourceId").asLong(2));
        root.set("defaultDateRange", metadata.path("defaultDateRange"));
        root.set("piiColumns", metadata.path("piiColumns"));
        root.set("metadata", metadata);
        ArrayNode metrics = root.putArray("metrics");
        definitions.forEach(metrics::add);
        root.set("glossary", SemanticDocuments.normalizeGlossary(mapper, store.glossaryOf(resolved), definitions));
        SemanticCatalog view = new SemanticCatalog(mapper);
        view.replace(root, resolved);
        catalogCache.put(resolved, view);
        return view;
    }

    public Map<String, Object> overview() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put("published", 0);
        counts.put("draft", 0);
        counts.put("ready", 0);
        counts.put("disabled", 0);
        List<Map<String, Object>> pending = new ArrayList<>();
        for (Map<String, Object> metric : store.listMetrics()) {
            String status = String.valueOf(metric.get("status"));
            counts.put(status, counts.getOrDefault(status, 0) + 1);
            if ("draft".equals(status) || "ready".equals(status) || "validating".equals(status)) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("metricId", metric.get("id"));
                item.put("status", status);
                item.put("reason", "ready".equals(status) ? "待发布" : "草稿待校验");
                pending.add(item);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("publishedVersion", store.currentVersion().orElse(null));
        out.put("counts", counts);
        out.put("pending", pending);
        return out;
    }

    public List<Map<String, Object>> listMetrics(String status, String domain, String q) {
        String query = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> metric : store.listMetrics()) {
            if (status != null && !status.isBlank() && !status.equals(metric.get("status"))) {
                continue;
            }
            if (domain != null && !domain.isBlank() && !domain.equals(metric.get("domain"))) {
                continue;
            }
            String haystack = (metric.get("id") + " " + metric.get("title") + " " + metric.get("domain")).toLowerCase(Locale.ROOT);
            if (!query.isEmpty() && !haystack.contains(query)) {
                continue;
            }
            store.draft(String.valueOf(metric.get("id")))
                    .or(() -> store.publishedDefinition(String.valueOf(metric.get("id"))))
                    .ifPresent(definition -> {
                        metric.put("formula", definition.path("formula").asText(""));
                        metric.put("unit", definition.path("unit").asText(""));
                    });
            rows.add(metric);
        }
        return rows;
    }

    @Transactional
    public Map<String, Object> createMetric(Map<String, Object> request) {
        String id = text(request.get("id"));
        String title = text(request.get("title"));
        String domain = text(request.get("domain"));
        if (!METRIC_ID.matcher(id).matches()) {
            throw new IllegalArgumentException("指标 ID 需为小写字母开头的字母数字下划线");
        }
        if (title.isBlank() || domain.isBlank()) {
            throw new IllegalArgumentException("业务名和领域不能为空");
        }
        if (store.findMetric(id).isPresent()) {
            throw new IllegalArgumentException("指标已存在：" + id);
        }
        ObjectNode definition = mapper.createObjectNode();
        definition.put("id", id);
        definition.put("title", title);
        definition.put("domain", domain);
        definition.put("certified", false);
        definition.put("schema", "");
        definition.put("table", "");
        definition.put("formula", "");
        definition.put("unit", "");
        definition.put("periodKind", "date-range");
        definition.put("compileStrategy", SemanticCatalog.defaultStrategy(id));
        definition.put("compileSql", "");
        definition.put("latestPeriodSql", "");
        definition.putArray("aliases").add(title);
        definition.putArray("sampleQuestions");
        definition.putArray("examples");
        store.upsertMetric(id, title, domain, "draft", false, null, false);
        store.saveDraft(id, definition);
        return metricDetail(id);
    }

    public Map<String, Object> metricDetail(String id) {
        Map<String, Object> metric = store.findMetric(id)
                .orElseThrow(() -> new NoSuchElementException("指标不存在：" + id));
        JsonNode editing = editingDefinition(id);
        Map<String, Object> out = new LinkedHashMap<>(metric);
        out.put("definition", mapper.convertValue(editing, Map.class));
        store.publishedDefinition(id)
                .or(() -> store.lastDefinition(id))
                .ifPresent(published -> out.put("published", mapper.convertValue(published, Map.class)));
        out.put("editable", "draft".equals(metric.get("status")));
        return out;
    }

    @Transactional
    public Map<String, Object> saveDraft(String id, Map<String, Object> request) {
        Map<String, Object> metric = requireMetric(id);
        String status = String.valueOf(metric.get("status"));
        if (!"draft".equals(status) && !"ready".equals(status)) {
            throw new IllegalArgumentException("当前状态是 " + status + "，不能保存草稿。允许状态：draft / ready");
        }
        ObjectNode definition = mapper.valueToTree(request);
        definition.put("id", id);
        SemanticCatalog.Metric parsed = SemanticCatalog.readMetric(definition);
        store.upsertMetric(id, parsed.title(), parsed.domain(), "draft", parsed.certified(),
                textOrNull(metric.get("publishedVersion")), Boolean.TRUE.equals(metric.get("everPublished")));
        store.saveDraft(id, enrich(definition));
        return metricDetail(id);
    }

    @Transactional
    public void deleteDraft(String id) {
        Map<String, Object> metric = requireMetric(id);
        if (Boolean.TRUE.equals(metric.get("everPublished"))) {
            throw new IllegalArgumentException("已发布过的指标不能删除");
        }
        String status = String.valueOf(metric.get("status"));
        if (!"draft".equals(status) && !"disabled".equals(status)) {
            throw new IllegalArgumentException("当前状态是 " + status + "，不能删除。允许状态：draft / disabled");
        }
        store.deleteMetric(id);
    }

    @Transactional
    public Map<String, Object> revise(String id) {
        Map<String, Object> metric = requireMetric(id);
        requireStatus(metric, "published", "修订");
        JsonNode published = store.publishedDefinition(id)
                .orElseThrow(() -> new IllegalArgumentException("没有可修订的发布定义"));
        store.saveDraft(id, published);
        store.upsertMetric(id, String.valueOf(metric.get("title")), String.valueOf(metric.get("domain")),
                "draft", Boolean.TRUE.equals(metric.get("certified")),
                textOrNull(metric.get("publishedVersion")), true);
        return metricDetail(id);
    }

    @Transactional
    public Map<String, Object> disable(String id) {
        Map<String, Object> metric = requireMetric(id);
        requireStatus(metric, "published", "停用");
        String previousVersion = store.currentVersion().orElse(INITIAL_VERSION);
        List<JsonNode> previousItems = store.releaseItems(previousVersion);
        String nextVersion = nextVersion(previousVersion);
        JsonNode glossary = currentGlossary();
        JsonNode metadata = currentMetadata();
        store.insertRelease(nextVersion, "停用指标 " + id, "admin", glossary, metadata, true);
        for (JsonNode item : previousItems) {
            String metricId = item.path("id").asText();
            if (!id.equals(metricId)) {
                store.insertReleaseItem(nextVersion, metricId, item);
            }
        }
        store.upsertMetric(id, String.valueOf(metric.get("title")), String.valueOf(metric.get("domain")),
                "disabled", Boolean.TRUE.equals(metric.get("certified")),
                textOrNull(metric.get("publishedVersion")), true);
        store.deleteDraft(id);
        store.saveGlossary("published", glossary);
        store.saveGlossary("metadata-published", metadata);
        reloadPublished();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("metricId", id);
        out.put("status", "disabled");
        out.put("version", nextVersion);
        return out;
    }

    @Transactional
    public Map<String, Object> enable(String id) {
        Map<String, Object> metric = requireMetric(id);
        requireStatus(metric, "disabled", "启用");
        JsonNode published = store.lastDefinition(id)
                .orElseThrow(() -> new IllegalArgumentException("没有可启用的历史口径"));
        store.saveDraft(id, published);
        store.upsertMetric(id, String.valueOf(metric.get("title")), String.valueOf(metric.get("domain")),
                "draft", Boolean.TRUE.equals(metric.get("certified")),
                textOrNull(metric.get("publishedVersion")), true);
        return metricDetail(id);
    }

    @Transactional
    public Map<String, Object> validate(String id) {
        Map<String, Object> metric = requireMetric(id);
        requireStatus(metric, "draft", "校验");
        store.upsertMetric(id, String.valueOf(metric.get("title")), String.valueOf(metric.get("domain")),
                "validating", Boolean.TRUE.equals(metric.get("certified")),
                textOrNull(metric.get("publishedVersion")), Boolean.TRUE.equals(metric.get("everPublished")));
        JsonNode definition = store.draft(id).orElseThrow(() -> new IllegalArgumentException("没有草稿可校验"));
        List<Map<String, Object>> checks = runChecks(id, definition);
        boolean ok = checks.stream().allMatch(item -> Boolean.TRUE.equals(item.get("ok")));
        String next = ok ? "ready" : "draft";
        SemanticCatalog.Metric parsed = SemanticCatalog.readMetric(definition);
        store.upsertMetric(id, parsed.title(), parsed.domain(), next, parsed.certified(),
                textOrNull(metric.get("publishedVersion")), Boolean.TRUE.equals(metric.get("everPublished")));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", ok);
        out.put("status", next);
        out.put("checks", checks);
        return out;
    }

    public Map<String, Object> compileExample(String id, String exampleId) {
        JsonNode definition = editingDefinition(id);
        SemanticCatalog.Metric metric = SemanticCatalog.readMetric(definition);
        SemanticCatalog.Example example = requireExample(metric, exampleId);
        SemanticCatalog view = catalog.overlay(metric);
        Map<String, Object> compiled = askData.compileQuestion(view, example.question(), id);
        if (!Boolean.TRUE.equals(compiled.get("matched")) || !id.equals(compiled.get("metricId"))) {
            throw new IllegalArgumentException("样例未能按当前指标编译：" + example.question());
        }
        compiled.put("exampleId", example.id());
        compiled.put("draft", true);
        return compiled;
    }

    public Map<String, Object> previewExample(String id, String exampleId) {
        JsonNode definition = editingDefinition(id);
        SemanticCatalog.Metric metric = SemanticCatalog.readMetric(definition);
        SemanticCatalog.Example example = requireExample(metric, exampleId);
        SemanticCatalog view = catalog.overlay(metric);
        Map<String, Object> preview = askData.previewQuestion(view, example.question(), id);
        if (!Boolean.TRUE.equals(preview.get("matched")) || !id.equals(preview.get("metricId"))) {
            throw new IllegalArgumentException("样例未能按当前指标试问：" + example.question());
        }
        preview.put("exampleId", example.id());
        preview.put("draft", !"published".equals(requireMetric(id).get("status")));
        return preview;
    }

    @Transactional
    public Map<String, Object> publish(String id) {
        Map<String, Object> metric = requireMetric(id);
        requireStatus(metric, "ready", "发布");
        JsonNode definition = store.draft(id).orElseThrow(() -> new IllegalArgumentException("没有待发布草稿"));
        String previousVersion = store.currentVersion().orElse(INITIAL_VERSION);
        List<JsonNode> previousItems = store.releaseItems(previousVersion);
        String nextVersion = nextVersion(previousVersion);
        JsonNode glossary = currentGlossary();
        JsonNode metadata = currentMetadata();
        store.insertRelease(nextVersion, "发布指标 " + id, "admin", glossary, metadata, true);
        for (JsonNode item : previousItems) {
            String metricId = item.path("id").asText();
            if (!id.equals(metricId)) {
                store.insertReleaseItem(nextVersion, metricId, item);
            }
        }
        store.insertReleaseItem(nextVersion, id, definition);
        SemanticCatalog.Metric parsed = SemanticCatalog.readMetric(definition);
        store.upsertMetric(id, parsed.title(), parsed.domain(), "published", parsed.certified(), nextVersion, true);
        store.deleteDraft(id);
        store.saveGlossary("published", glossary);
        store.saveGlossary("metadata-published", metadata);
        reloadPublished();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("metricId", id);
        out.put("status", "published");
        out.put("version", nextVersion);
        return out;
    }

    public List<Map<String, Object>> releases() {
        return store.listReleases();
    }

    public Map<String, Object> releaseDetail(String version) {
        Map<String, Object> release = store.findRelease(version)
                .orElseThrow(() -> new NoSuchElementException("发布版本不存在：" + version));
        List<Map<String, Object>> metrics = new ArrayList<>();
        for (JsonNode item : store.releaseItems(version)) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", item.path("id").asText());
            row.put("title", item.path("title").asText());
            row.put("domain", item.path("domain").asText());
            row.put("formula", item.path("formula").asText());
            metrics.add(row);
        }
        release.put("metrics", metrics);
        return release;
    }

    @Transactional
    public Map<String, Object> rollback(String version) {
        store.findRelease(version).orElseThrow(() -> new NoSuchElementException("发布版本不存在：" + version));
        String nextVersion = nextVersion(store.currentVersion().orElse(INITIAL_VERSION));
        Map<String, Object> target = store.findRelease(version).orElseThrow();
        JsonNode glossary = SemanticDocuments.normalizeGlossary(mapper, mapper.valueToTree(target.get("glossary")), store.releaseItems(version));
        JsonNode metadata = SemanticDocuments.normalizeMetadata(mapper, mapper.valueToTree(target.get("metadata")), store.releaseItems(version));
        store.insertRelease(nextVersion, "回滚到 " + version, "admin", glossary, metadata, true);
        List<String> restored = new ArrayList<>();
        for (JsonNode item : store.releaseItems(version)) {
            String metricId = item.path("id").asText();
            store.insertReleaseItem(nextVersion, metricId, item);
            SemanticCatalog.Metric parsed = SemanticCatalog.readMetric(item);
            store.upsertMetric(metricId, parsed.title(), parsed.domain(), "published", parsed.certified(), nextVersion, true);
            store.deleteDraft(metricId);
            restored.add(metricId);
        }
        for (String metricId : store.metricIds()) {
            if (!restored.contains(metricId)) {
                Map<String, Object> metric = requireMetric(metricId);
                store.upsertMetric(metricId, String.valueOf(metric.get("title")), String.valueOf(metric.get("domain")),
                        "disabled", Boolean.TRUE.equals(metric.get("certified")),
                        textOrNull(metric.get("publishedVersion")), Boolean.TRUE.equals(metric.get("everPublished")));
            }
        }
        store.saveGlossary("published", glossary);
        store.saveGlossary("metadata-published", metadata);
        store.saveGlossary("draft", glossary);
        store.saveGlossary("metadata-draft", metadata);
        reloadPublished();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("version", nextVersion);
        out.put("restoredFrom", version);
        return out;
    }

    private List<Map<String, Object>> runChecks(String id, JsonNode definition) {
        List<Map<String, Object>> checks = new ArrayList<>();
        SemanticCatalog.Metric metric = SemanticCatalog.readMetric(definition);
        checks.add(check("identity", !metric.id().isBlank() && !metric.title().isBlank() && !metric.unit().isBlank()
                && !metric.schema().isBlank() && !metric.table().isBlank(), "指标 ID、业务名、单位、来源表必须完整"));
        checks.add(check("formula", !metric.formula().isBlank() && !metric.periodKind().isBlank()
                && !metric.compileStrategy().isBlank(), "公式、时间类型、编译策略必须完整"));
        String expected = SemanticCatalog.defaultStrategy(id);
        boolean templated = metric.compileSql() != null && !metric.compileSql().isBlank();
        boolean known = isKnownCompiledMetric(id);
        checks.add(check("strategy", templated
                        ? "sql".equals(metric.compileStrategy()) || "sql_then_compute".equals(metric.compileStrategy())
                        : expected.equals(metric.compileStrategy()),
                templated ? "配置 SQL 模板时编译策略应为 sql 或 sql_then_compute" : "编译策略应为 " + expected));
        checks.add(check("compileSql", known || templated, "新指标需要填写编译 SQL 模板"));
        checks.add(check("examples", !metric.examples().isEmpty(), "至少需要 1 条查询样例"));
        SemanticCatalog view = catalog.overlay(metric);
        boolean compileOk = !metric.examples().isEmpty();
        String compileMessage = compileOk ? "样例可编译" : "没有可编译的查询样例";
        boolean previewOk = compileOk;
        String previewMessage = compileOk ? "试查询成功" : "没有可试问的查询样例";
        for (SemanticCatalog.Example example : metric.examples()) {
            try {
                Map<String, Object> compiled = askData.compileQuestion(view, example.question(), id);
                if (!Boolean.TRUE.equals(compiled.get("matched")) || !id.equals(String.valueOf(compiled.get("metricId")))) {
                    compileOk = false;
                    compileMessage = "样例 " + example.id() + " 无法按当前指标编译";
                    break;
                }
                SqlGuard.validate(String.valueOf(compiled.get("sql")));
            } catch (Exception ex) {
                compileOk = false;
                compileMessage = "样例 " + example.id() + " 无法编译：" + ex.getMessage();
                break;
            }
        }
        checks.add(check("compile", compileOk, compileMessage));
        if (compileOk) {
            for (SemanticCatalog.Example example : metric.examples()) {
                try {
                    Map<String, Object> preview = askData.previewQuestion(view, example.question(), id);
                    if (!Boolean.TRUE.equals(preview.get("matched")) || preview.get("queryId") == null) {
                        previewOk = false;
                        previewMessage = "样例 " + example.id() + " 试查询未能回挂定义";
                        break;
                    }
                } catch (Exception ex) {
                    previewOk = false;
                    previewMessage = "样例 " + example.id() + " 试查询失败：" + ex.getMessage();
                    break;
                }
            }
        } else {
            previewOk = false;
            previewMessage = "编译未通过，跳过试查询";
        }
        checks.add(check("preview", previewOk, previewMessage));
        return checks;
    }

    public Map<String, Object> glossary() {
        ensureDraftDocuments();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("publishedVersion", store.currentVersion().orElse(null));
        out.put("published", mapper.convertValue(currentGlossary(), Map.class));
        out.put("draft", mapper.convertValue(draftGlossary(), Map.class));
        out.put("dirty", !draftGlossary().equals(currentGlossary()));
        return out;
    }

    @Transactional
    public Map<String, Object> saveGlossary(Map<String, Object> request) {
        JsonNode glossary = SemanticDocuments.normalizeGlossary(mapper, mapper.valueToTree(request), store.publishedDefinitions());
        List<Map<String, Object>> checks = SemanticDocuments.validateGlossary(glossary, store.listMetrics());
        boolean ok = checks.stream().allMatch(item -> Boolean.TRUE.equals(item.get("ok")));
        if (!ok) {
            throw new IllegalArgumentException(String.valueOf(checks.stream()
                    .filter(item -> !Boolean.TRUE.equals(item.get("ok")))
                    .findFirst()
                    .map(item -> item.get("message"))
                    .orElse("业务语义校验未通过")));
        }
        store.saveGlossary("draft", glossary);
        return glossary();
    }

    public Map<String, Object> validateGlossary() {
        JsonNode glossary = draftGlossary();
        List<Map<String, Object>> checks = SemanticDocuments.validateGlossary(glossary, store.listMetrics());
        boolean ok = checks.stream().allMatch(item -> Boolean.TRUE.equals(item.get("ok")));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", ok);
        out.put("checks", checks);
        return out;
    }

    @Transactional
    public Map<String, Object> publishGlossary() {
        Map<String, Object> validated = validateGlossary();
        if (!Boolean.TRUE.equals(validated.get("ok"))) {
            throw new IllegalArgumentException("业务语义校验未通过，不能发布");
        }
        return publishSnapshot("发布业务语义", draftGlossary(), currentMetadata());
    }

    public Map<String, Object> metadata() {
        ensureDraftDocuments();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("publishedVersion", store.currentVersion().orElse(null));
        out.put("published", mapper.convertValue(currentMetadata(), Map.class));
        out.put("draft", mapper.convertValue(draftMetadata(), Map.class));
        out.put("dirty", !draftMetadata().equals(currentMetadata()));
        return out;
    }

    @Transactional
    public Map<String, Object> saveMetadata(Map<String, Object> request) {
        JsonNode metadata = SemanticDocuments.normalizeMetadata(mapper, mapper.valueToTree(request), store.publishedDefinitions());
        List<Map<String, Object>> checks = SemanticDocuments.validateMetadata(metadata);
        boolean ok = checks.stream().allMatch(item -> Boolean.TRUE.equals(item.get("ok")));
        if (!ok) {
            throw new IllegalArgumentException("元数据不完整，不能保存");
        }
        store.saveGlossary("metadata-draft", metadata);
        return metadata();
    }

    public Map<String, Object> validateMetadata() {
        List<Map<String, Object>> checks = SemanticDocuments.validateMetadata(draftMetadata());
        boolean ok = checks.stream().allMatch(item -> Boolean.TRUE.equals(item.get("ok")));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", ok);
        out.put("checks", checks);
        return out;
    }

    @Transactional
    public Map<String, Object> publishMetadata() {
        Map<String, Object> validated = validateMetadata();
        if (!Boolean.TRUE.equals(validated.get("ok"))) {
            throw new IllegalArgumentException("元数据校验未通过，不能发布");
        }
        return publishSnapshot("发布元数据", currentGlossary(), draftMetadata());
    }

    public Map<String, Object> publishedCatalog(String version) {
        SemanticCatalog view = catalogFor(version);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("semanticVersion", view.version());
        out.put("defaultTenant", view.defaultTenant());
        out.put("defaultDatasourceId", view.defaultDatasourceId());
        out.put("metrics", view.metrics().stream().map(SemanticCatalog::toDefinition).toList());
        out.put("glossary", mapper.convertValue(view.glossary(), Map.class));
        out.put("metadata", mapper.convertValue(view.root().path("metadata"), Map.class));
        return out;
    }

    public Map<String, Object> publishedCatalogForAgent(String version) {
        return compactCatalogForAgent(publishedCatalog(version));
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> compactCatalogForAgent(Map<String, Object> catalog) {
        Map<String, Object> out = new LinkedHashMap<>(catalog);
        Object metadataRaw = out.get("metadata");
        if (metadataRaw instanceof Map<?, ?> metadata) {
            Map<String, Object> compactMetadata = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : metadata.entrySet()) {
                if ("blockedTables".equals(String.valueOf(entry.getKey()))) {
                    continue;
                }
                compactMetadata.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            out.put("metadata", compactMetadata);
        }
        return out;
    }

    public Map<String, Object> publishedMetric(String id, String version) {
        SemanticCatalog view = catalogFor(version);
        SemanticCatalog.Metric metric = view.require(id);
        Map<String, Object> out = SemanticCatalog.toDefinition(metric);
        out.put("semanticVersion", view.version());
        return out;
    }

    public Map<String, Object> compilePublished(Map<String, Object> request) {
        String question = text(request.get("question"));
        String metricId = text(request.get("metricId"));
        String version = text(request.get("semanticVersion"));
        if (question.isBlank() && !metricId.isBlank()) {
            SemanticCatalog view = catalogFor(version);
            SemanticCatalog.Metric metric = view.require(metricId);
            if (metric.examples().isEmpty()) {
                throw new IllegalArgumentException("指标没有可编译的查询样例");
            }
            question = metric.examples().get(0).question();
        }
        AskQueryContext.apply(number(request.get("datasourceId")), text(request.get("tenantId")), version);
        try {
            return askData.compilePublished(question, metricId.isBlank() ? null : metricId, version);
        } finally {
            AskQueryContext.clear();
        }
    }

    public Map<String, Object> queryPublished(Map<String, Object> request) {
        String question = text(request.get("question"));
        String metricId = text(request.get("metricId"));
        String version = text(request.get("semanticVersion"));
        if (question.isBlank() && !metricId.isBlank()) {
            SemanticCatalog view = catalogFor(version);
            SemanticCatalog.Metric metric = view.require(metricId);
            if (metric.examples().isEmpty()) {
                throw new IllegalArgumentException("指标没有可查询的样例");
            }
            question = metric.examples().get(0).question();
        }
        AskQueryContext.apply(number(request.get("datasourceId")), text(request.get("tenantId")), version);
        try {
            return askData.queryPublished(question, metricId.isBlank() ? null : metricId, version);
        } finally {
            AskQueryContext.clear();
        }
    }

    public Map<String, Object> publishedExample(String exampleId, String version) {
        SemanticCatalog view = catalogFor(version);
        for (SemanticCatalog.Metric metric : view.metrics()) {
            for (SemanticCatalog.Example example : metric.examples()) {
                if (example.id().equals(exampleId)) {
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("semanticVersion", view.version());
                    out.put("metricId", metric.id());
                    out.put("id", example.id());
                    out.put("question", example.question());
                    out.put("semanticQuery", example.semanticQuery());
                    out.put("formula", metric.formula());
                    return out;
                }
            }
        }
        throw new NoSuchElementException("样例不存在：" + exampleId);
    }

    private Map<String, Object> publishSnapshot(String summary, JsonNode glossary, JsonNode metadata) {
        String previousVersion = store.currentVersion().orElse(INITIAL_VERSION);
        List<JsonNode> previousItems = store.releaseItems(previousVersion);
        String nextVersion = nextVersion(previousVersion);
        store.insertRelease(nextVersion, summary, "admin", glossary, metadata, true);
        for (JsonNode item : previousItems) {
            store.insertReleaseItem(nextVersion, item.path("id").asText(), item);
        }
        store.saveGlossary("published", glossary);
        store.saveGlossary("metadata-published", metadata);
        store.saveGlossary("draft", glossary);
        store.saveGlossary("metadata-draft", metadata);
        reloadPublished();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("version", nextVersion);
        out.put("summary", summary);
        return out;
    }

    private void ensureDraftDocuments() {
        if (store.document("draft").isEmpty()) {
            store.saveGlossary("draft", currentGlossary());
        }
        if (store.document("metadata-draft").isEmpty()) {
            store.saveGlossary("metadata-draft", currentMetadata());
        }
        if (store.document("published").isEmpty()) {
            store.saveGlossary("published", currentGlossary());
        }
        if (store.document("metadata-published").isEmpty()) {
            store.saveGlossary("metadata-published", currentMetadata());
        }
    }

    private JsonNode currentGlossary() {
        return SemanticDocuments.normalizeGlossary(mapper, store.publishedGlossary(), store.publishedDefinitions());
    }

    private JsonNode currentMetadata() {
        JsonNode stored = store.publishedMetadata();
        if (stored == null || stored.isEmpty()) {
            stored = store.document("metadata-published").orElse(mapper.createObjectNode());
        }
        return SemanticDocuments.normalizeMetadata(mapper, stored, store.publishedDefinitions());
    }

    private JsonNode draftGlossary() {
        return SemanticDocuments.normalizeGlossary(mapper,
                store.document("draft").orElse(currentGlossary()),
                store.publishedDefinitions());
    }

    private JsonNode draftMetadata() {
        return SemanticDocuments.normalizeMetadata(mapper,
                store.document("metadata-draft").orElse(currentMetadata()),
                store.publishedDefinitions());
    }

    private JsonNode editingDefinition(String id) {
        return store.draft(id).or(() -> store.publishedDefinition(id)).or(() -> store.lastDefinition(id))
                .orElseThrow(() -> new NoSuchElementException("指标定义不存在：" + id));
    }

    private Map<String, Object> requireMetric(String id) {
        return store.findMetric(id).orElseThrow(() -> new NoSuchElementException("指标不存在：" + id));
    }

    private static SemanticCatalog.Example requireExample(SemanticCatalog.Metric metric, String exampleId) {
        return metric.examples().stream()
                .filter(example -> example.id().equals(exampleId))
                .findFirst()
                .orElseThrow(() -> new NoSuchElementException("样例不存在：" + exampleId));
    }

    private static void requireStatus(Map<String, Object> metric, String expected, String action) {
        String status = String.valueOf(metric.get("status"));
        if (!expected.equals(status)) {
            throw new IllegalArgumentException("当前状态是 " + status + "，不能" + action + "。允许状态：" + expected);
        }
    }

    private ObjectNode enrich(JsonNode node) {
        ObjectNode definition = node.deepCopy();
        SemanticCatalog.Metric metric = SemanticCatalog.readMetric(definition);
        definition.put("compileStrategy", metric.compileStrategy());
        definition.put("compileSql", metric.compileSql());
        definition.put("latestPeriodSql", metric.latestPeriodSql());
        ArrayNode examples = definition.putArray("examples");
        ArrayNode samples = definition.putArray("sampleQuestions");
        for (SemanticCatalog.Example example : metric.examples()) {
            ObjectNode item = examples.addObject();
            item.put("id", example.id());
            item.put("question", example.question());
            item.set("semanticQuery", mapper.valueToTree(example.semanticQuery().isEmpty()
                    ? SemanticCatalog.defaultQuery(metric.id(), example.question())
                    : example.semanticQuery()));
            samples.add(example.question());
        }
        return definition;
    }

    private static boolean isKnownCompiledMetric(String id) {
        return switch (id) {
            case "planning_demand", "mrp_accuracy", "pr_release_rate", "forecast_release_rate",
                    "call_release_rate", "urgent_qty", "plan_wave_rate", "demand_fulfill_rate",
                    "commit_achieve_rate", "manual_rp", "mps_balance", "onhand_inventory",
                    "available_inventory", "purchase_order", "sales_order" -> true;
            default -> false;
        };
    }

    private static Map<String, Object> check(String name, boolean ok, String message) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("name", name);
        item.put("ok", ok);
        if (!ok) {
            item.put("message", message);
        }
        return item;
    }

    private static Long number(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value == null || String.valueOf(value).isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    static String nextVersion(String current) {
        String[] parts = current.split("\\.");
        if (parts.length != 3) {
            return current + ".1";
        }
        int patch = Integer.parseInt(parts[2]) + 1;
        return parts[0] + "." + parts[1] + "." + patch;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static String textOrNull(Object value) {
        String text = text(value);
        return text.isBlank() || "null".equals(text) ? null : text;
    }
}
