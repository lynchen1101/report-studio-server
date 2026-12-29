package com.reportstudio.ask;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.reportstudio.query.SchemaCatalogService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class AskRetrieveService {
    private static final Logger LOG = LoggerFactory.getLogger(AskRetrieveService.class);
    private static final long INDEX_TTL_MS = 15 * 60_000L;
    private static final List<List<String>> DOMAIN_ALIASES = List.of(
            List.of("物料清单", "BOM", "bom", "in_bom"),
            List.of("即时库存", "现有库存", "库存总量", "inventory"),
            List.of("可用库存", "可用量"),
            List.of("采购订单", "采购", "PO"),
            List.of("销售订单", "销售", "SO"),
            List.of("任务令", "工单"),
            List.of("齐套率", "欠齐套率", "时欠", "齐套"),
            List.of("欠料", "缺料")
    );

    private final JdbcTemplate jdbc;
    private final SchemaCatalogService schemas;
    private final SemanticAdminService semantic;
    private final ObjectMapper mapper;
    private final ConcurrentHashMap<Long, CachedIndex> cache = new ConcurrentHashMap<>();
    private final Set<Long> refreshing = ConcurrentHashMap.newKeySet();
    private final Object rebuildLock = new Object();

    public AskRetrieveService(JdbcTemplate jdbc,
                              SchemaCatalogService schemas,
                              SemanticAdminService semantic,
                              ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.schemas = schemas;
        this.semantic = semantic;
        this.mapper = mapper;
    }

    public Map<String, Object> search(String query, long datasourceId, String tenantId, Set<String> blocked) {
        ensureIndex(datasourceId, blocked);
        String question = query == null ? "" : query.trim();
        List<String> keys = expandKeys(question, glossaryGroups());
        CachedIndex index = cache.get(datasourceId);
        List<RetrieveDoc> docs = index == null ? List.of() : index.docs;
        Map<String, Map<String, Object>> tables = new LinkedHashMap<>();
        List<Map<String, Object>> documents = new ArrayList<>();
        List<Map<String, Object>> glossaryHits = new ArrayList<>();
        for (RetrieveDoc doc : docs) {
            int score = scoreDoc(doc, question, keys);
            if (score <= 0) {
                continue;
            }
            switch (doc.kind) {
                case "table" -> mergeTable(tables, doc, score, "检索索引·表", blocked);
                case "field" -> mergeField(tables, doc, score, blocked);
                case "document" -> documents.add(documentHit(doc, score));
                case "glossary" -> glossaryHits.add(glossaryHit(doc, score));
                default -> {
                }
            }
        }
        documents.sort((a, b) -> Integer.compare(scoreOf(b), scoreOf(a)));
        glossaryHits.sort((a, b) -> Integer.compare(scoreOf(b), scoreOf(a)));
        List<Map<String, Object>> tableHits = new ArrayList<>(tables.values());
        tableHits.sort((a, b) -> Integer.compare(scoreOf(b), scoreOf(a)));
        if (tableHits.size() > 40) {
            tableHits = new ArrayList<>(tableHits.subList(0, 40));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("query", question);
        out.put("keywords", keys);
        out.put("tables", tableHits);
        out.put("documents", documents.size() > 5 ? documents.subList(0, 5) : documents);
        out.put("glossary", glossaryHits.size() > 5 ? glossaryHits.subList(0, 5) : glossaryHits);
        out.put("examples", recallExamples(question, datasourceId, tenantId));
        out.put("retrieveMode", "index");
        return out;
    }

    public List<Map<String, Object>> recallExamples(String question, long datasourceId, String tenantId) {
        String asked = question == null ? "" : question.trim();
        if (asked.isBlank()) {
            return List.of();
        }
        List<Map<String, Object>> rows;
        try {
            rows = jdbc.query("""
                    SELECT id, question, sql_text, schema_name, table_name, tenant_id, created_at
                    FROM rs_ask_sql_example
                    WHERE datasource_id = ? AND reviewed = TRUE
                    ORDER BY created_at DESC
                    LIMIT 200
                    """, (rs, index) -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", rs.getString("id"));
                row.put("question", rs.getString("question"));
                row.put("sql", rs.getString("sql_text"));
                row.put("schema", rs.getString("schema_name"));
                row.put("table", rs.getString("table_name"));
                row.put("tenantId", rs.getString("tenant_id"));
                row.put("createdAt", String.valueOf(rs.getTimestamp("created_at")));
                return row;
            }, datasourceId);
        } catch (RuntimeException ex) {
            return List.of();
        }
        List<Map<String, Object>> hits = new ArrayList<>();
        List<String> keys = expandKeys(asked, glossaryGroups());
        for (Map<String, Object> row : rows) {
            String exampleQuestion = String.valueOf(row.getOrDefault("question", ""));
            int score = exampleScore(asked, exampleQuestion, keys);
            if (score < 28) {
                continue;
            }
            if (tenantId != null && !tenantId.isBlank()
                    && row.get("tenantId") != null
                    && !tenantId.equals(String.valueOf(row.get("tenantId")))) {
                continue;
            }
            Map<String, Object> hit = new LinkedHashMap<>(row);
            hit.put("score", score);
            hits.add(hit);
        }
        hits.sort((a, b) -> Integer.compare(scoreOf(b), scoreOf(a)));
        return hits.size() > 3 ? new ArrayList<>(hits.subList(0, 3)) : hits;
    }

    public void saveExample(String question, String sql, long datasourceId, String tenantId, String schema, String table) {
        String asked = question == null ? "" : question.trim();
        String text = sql == null ? "" : sql.trim();
        if (asked.isBlank() || text.isBlank()) {
            return;
        }
        try {
            jdbc.update("""
                    INSERT INTO rs_ask_sql_example
                      (id, datasource_id, tenant_id, question, sql_text, schema_name, table_name, reviewed)
                    VALUES (?, ?, ?, ?, ?, ?, ?, FALSE)
                    """, UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                    datasourceId, tenantId, asked, text, blankToNull(schema), blankToNull(table));
        } catch (RuntimeException ex) {
            LOG.warn("保存探索 SQL 样例失败：{}", ex.getMessage());
        }
    }

    public List<Map<String, Object>> listExamples(boolean reviewed) {
        try {
            return jdbc.query("""
                    SELECT id, datasource_id, tenant_id, question, sql_text, schema_name, table_name,
                           reviewed, created_at
                    FROM rs_ask_sql_example
                    WHERE reviewed = ?
                    ORDER BY created_at DESC
                    LIMIT 200
                    """, (rs, index) -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", rs.getString("id"));
                row.put("datasourceId", rs.getLong("datasource_id"));
                row.put("tenantId", rs.getString("tenant_id"));
                row.put("question", rs.getString("question"));
                row.put("sql", rs.getString("sql_text"));
                row.put("schema", rs.getString("schema_name"));
                row.put("table", rs.getString("table_name"));
                row.put("reviewed", rs.getBoolean("reviewed"));
                row.put("createdAt", String.valueOf(rs.getTimestamp("created_at")));
                return row;
            }, reviewed);
        } catch (RuntimeException ex) {
            return List.of();
        }
    }

    public Map<String, Object> reviewExample(String id, boolean reviewed) {
        int updated = jdbc.update(
                "UPDATE rs_ask_sql_example SET reviewed = ? WHERE id = ?",
                reviewed,
                id
        );
        if (updated == 0) {
            throw new NoSuchElementException("SQL 样例不存在");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("reviewed", reviewed);
        return out;
    }

    public void refreshDocuments() {
        cache.clear();
        try {
            jdbc.update("DELETE FROM rs_ask_retrieve_doc WHERE kind = 'document'");
            indexDocuments(0);
        } catch (RuntimeException ex) {
            LOG.warn("刷新文档检索索引失败：{}", ex.getMessage());
        }
    }

    public synchronized void ensureIndex(long datasourceId, Set<String> blocked) {
        Set<String> blockedView = blocked == null ? Set.of() : blocked;
        String signature = blockedSignature(blockedView);
        CachedIndex cached = cache.get(datasourceId);
        long now = System.currentTimeMillis();
        if (cached != null && hasTableDocs(cached.docs)) {
            if (!signature.equals(indexBlockedSignature(cached.docs))
                    || containsBlockedDocs(cached.docs, blockedView)) {
                refreshAsync(datasourceId, blockedView);
                return;
            }
            if (now - cached.loadedAt < INDEX_TTL_MS) {
                return;
            }
            if (hasStaleTableDocs(datasourceId)) {
                refreshAsync(datasourceId, blockedView);
            } else {
                cache.put(datasourceId, new CachedIndex(cached.docs, now));
            }
            return;
        }
        List<RetrieveDoc> loaded = loadDocs(datasourceId);
        if (!hasTableDocs(loaded)) {
            rebuild(datasourceId, blockedView);
            loaded = loadDocs(datasourceId);
            if (hasTableDocs(loaded)) {
                cache.put(datasourceId, new CachedIndex(loaded, System.currentTimeMillis()));
            }
            return;
        }
        cache.put(datasourceId, new CachedIndex(loaded, now));
        if (!signature.equals(indexBlockedSignature(loaded))
                || containsBlockedDocs(loaded, blockedView)
                || hasStaleTableDocs(datasourceId)) {
            refreshAsync(datasourceId, blockedView);
        }
    }

    private static boolean hasTableDocs(List<RetrieveDoc> docs) {
        return docs.stream().anyMatch(doc -> "table".equals(doc.kind));
    }

    private static String blockedSignature(Set<String> blocked) {
        List<String> sorted = new ArrayList<>();
        if (blocked != null) {
            sorted.addAll(blocked);
        }
        sorted.sort(String::compareTo);
        byte[] bytes = String.join("\n", sorted)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return UUID.nameUUIDFromBytes(bytes).toString().replace("-", "");
    }

    private static String indexBlockedSignature(List<RetrieveDoc> docs) {
        for (RetrieveDoc doc : docs) {
            if ("meta".equals(doc.kind) && "blocked_signature".equals(doc.refKey)) {
                return doc.body;
            }
        }
        return null;
    }

    /**
     * 已存在的旧索引可能包含后来被屏蔽的表。结果返回前还会再过滤一次，
     * 但发现索引里仍有屏蔽表时应尽快触发后台重建，把脏数据从索引本身清掉。
     */
    private static boolean containsBlockedDocs(List<RetrieveDoc> docs, Set<String> blocked) {
        if (blocked == null || blocked.isEmpty()) {
            return false;
        }
        for (RetrieveDoc doc : docs) {
            String schema = String.valueOf(doc.extra.getOrDefault("schema", ""));
            String table = "field".equals(doc.kind)
                    ? String.valueOf(doc.extra.getOrDefault("table", ""))
                    : String.valueOf(doc.extra.getOrDefault("name", ""));
            if (("table".equals(doc.kind) || "field".equals(doc.kind))
                    && !table.isBlank() && blocked(blocked, schema, table)) {
                return true;
            }
        }
        return false;
    }

    private boolean hasStaleTableDocs(long datasourceId) {
        try {
            Integer stale = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM rs_ask_retrieve_doc
                    WHERE datasource_id = ? AND kind = 'table'
                      AND updated_at < CURRENT_TIMESTAMP - INTERVAL '15 minutes'
                    """, Integer.class, datasourceId);
            return stale != null && stale > 0;
        } catch (RuntimeException ignored) {
            // H2/MySQL 可能不支持该 INTERVAL 写法，沿用已加载索引。
            return false;
        }
    }

    /**
     * 重建索引耗时可达数分钟，不能放进用户请求线程；继续用旧索引回答当前问题，
     * 同一数据源同一时刻只允许一个后台刷新任务。
     */
    private void refreshAsync(long datasourceId, Set<String> blocked) {
        if (!refreshing.add(datasourceId)) {
            return;
        }
        Set<String> blockedSnapshot = blocked == null ? Set.of() : Set.copyOf(blocked);
        CompletableFuture.runAsync(() -> {
            try {
                long started = System.currentTimeMillis();
                rebuild(datasourceId, blockedSnapshot);
                List<RetrieveDoc> refreshed = loadDocs(datasourceId);
                if (hasTableDocs(refreshed)) {
                    cache.put(datasourceId, new CachedIndex(refreshed, System.currentTimeMillis()));
                }
                LOG.info("问数检索索引后台刷新完成：datasourceId={}, durationMs={}",
                        datasourceId, System.currentTimeMillis() - started);
            } catch (RuntimeException ex) {
                LOG.warn("问数检索索引后台刷新失败：datasourceId={}, message={}",
                        datasourceId, ex.getMessage());
            } finally {
                refreshing.remove(datasourceId);
            }
        });
    }

    void rebuild(long datasourceId, Set<String> blocked) {
        synchronized (rebuildLock) {
            try {
                jdbc.update("DELETE FROM rs_ask_retrieve_doc WHERE datasource_id = ? AND kind <> 'document'", datasourceId);
                try {
                    indexGlossary(datasourceId);
                } catch (RuntimeException ex) {
                    LOG.warn("写入术语检索索引失败：{}", ex.getMessage());
                }
                try {
                    indexDocuments(0);
                } catch (RuntimeException ex) {
                    LOG.warn("写入文档检索索引失败：{}", ex.getMessage());
                }
                indexSchema(datasourceId, blocked);
                String signature = blockedSignature(blocked);
                insertBatch(Collections.singletonList(docRow(datasourceId, "meta", "blocked_signature",
                        "blocked_signature", signature, Map.of("signature", signature))));
            } catch (RuntimeException ex) {
                LOG.warn("重建问数检索索引失败：{}", ex.getMessage());
            }
        }
    }

    private void indexSchema(long datasourceId, Set<String> blocked) {
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> schemaRows = (List<Map<String, Object>>) schemas.catalog(datasourceId).get("schemas");
        List<Object[]> batch = new ArrayList<>();
        if (schemaRows != null) {
            for (Map<String, Object> schema : schemaRows) {
                String schemaName = String.valueOf(schema.get("name"));
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> tables = (List<Map<String, Object>>) schemas.tables(datasourceId, schemaName, "").get("tables");
                if (tables == null) {
                    continue;
                }
                for (Map<String, Object> table : tables) {
                    String name = String.valueOf(table.get("name"));
                    if (blocked(blocked, schemaName, name)) {
                        continue;
                    }
                    String comment = table.get("comment") == null ? "" : String.valueOf(table.get("comment"));
                    Map<String, Object> extra = new LinkedHashMap<>();
                    extra.put("schema", schemaName);
                    extra.put("name", name);
                    extra.put("type", table.get("type"));
                    extra.put("comment", comment);
                    batch.add(docRow(datasourceId, "table", schemaName + "." + name,
                            schemaName + "." + name, name + " " + comment, extra));
                }
            }
        }
        for (Map<String, Object> column : schemas.listColumns(datasourceId)) {
            String schemaName = String.valueOf(column.get("schema"));
            String tableName = String.valueOf(column.get("table"));
            if (blocked(blocked, schemaName, tableName)) {
                continue;
            }
            String columnName = String.valueOf(column.get("column"));
            String comment = column.get("comment") == null ? "" : String.valueOf(column.get("comment"));
            String tableComment = column.get("tableComment") == null ? "" : String.valueOf(column.get("tableComment"));
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("schema", schemaName);
            extra.put("table", tableName);
            extra.put("column", columnName);
            extra.put("comment", comment);
            extra.put("tableComment", tableComment);
            extra.put("type", column.get("type"));
            batch.add(docRow(datasourceId, "field", schemaName + "." + tableName + "." + columnName,
                    columnName, columnName + " " + comment + " " + tableName + " " + tableComment, extra));
        }
        insertBatch(batch);
    }

    private void indexGlossary(long datasourceId) {
        List<Object[]> batch = new ArrayList<>();
        LinkedHashMap<String, List<String>> unique = new LinkedHashMap<>();
        for (List<String> group : glossaryGroups()) {
            if (group.isEmpty()) {
                continue;
            }
            String term = group.get(0);
            if (term == null || term.isBlank()) {
                continue;
            }
            unique.merge(term, new ArrayList<>(group), (left, right) -> {
                LinkedHashSet<String> merged = new LinkedHashSet<>(left);
                merged.addAll(right);
                return new ArrayList<>(merged);
            });
        }
        for (Map.Entry<String, List<String>> entry : unique.entrySet()) {
            String term = entry.getKey();
            List<String> group = entry.getValue();
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("term", term);
            extra.put("aliases", group);
            batch.add(docRow(datasourceId, "glossary", term, term, String.join(" ", group), extra));
        }
        insertBatch(batch);
    }

    private void indexDocuments(long datasourceId) {
        jdbc.update("DELETE FROM rs_ask_retrieve_doc WHERE kind = 'document'");
        List<Map<String, Object>> docs;
        try {
            docs = jdbc.query("""
                    SELECT id, title, tags, content, enabled
                    FROM rs_ask_document
                    WHERE enabled = TRUE
                    """, (rs, index) -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", rs.getString("id"));
                row.put("title", rs.getString("title"));
                row.put("tags", rs.getString("tags"));
                row.put("content", rs.getString("content"));
                return row;
            });
        } catch (RuntimeException ex) {
            return;
        }
        List<Object[]> batch = new ArrayList<>();
        for (Map<String, Object> doc : docs) {
            String id = String.valueOf(doc.get("id"));
            String title = String.valueOf(doc.getOrDefault("title", ""));
            String tags = String.valueOf(doc.getOrDefault("tags", ""));
            String content = String.valueOf(doc.getOrDefault("content", ""));
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("id", id);
            extra.put("title", title);
            extra.put("tags", tags);
            extra.put("snippet", content.length() > 80 ? content.substring(0, 80) + "…" : content);
            batch.add(docRow(datasourceId, "document", id, title, title + " " + tags + " " + content, extra));
        }
        insertBatch(batch);
    }

    private List<RetrieveDoc> loadDocs(long datasourceId) {
        try {
            return jdbc.query("""
                    SELECT kind, ref_key, title, body, extra_json
                    FROM rs_ask_retrieve_doc
                    WHERE datasource_id = ? OR (kind = 'document' AND datasource_id = 0)
                    """, (rs, index) -> new RetrieveDoc(
                    rs.getString("kind"),
                    rs.getString("ref_key"),
                    rs.getString("title"),
                    rs.getString("body"),
                    readExtra(rs.getString("extra_json"))
            ), datasourceId);
        } catch (RuntimeException ex) {
            return List.of();
        }
    }

    private List<List<String>> glossaryGroups() {
        List<List<String>> groups = new ArrayList<>(DOMAIN_ALIASES);
        try {
            Map<String, Object> catalog = semantic.publishedCatalog(null);
            Object glossaryRaw = catalog.get("glossary");
            if (glossaryRaw instanceof Map<?, ?> glossary && glossary.get("terms") instanceof List<?> terms) {
                for (Object item : terms) {
                    if (!(item instanceof Map<?, ?> term)) {
                        continue;
                    }
                    String name = String.valueOf(term.get("term") == null ? "" : term.get("term")).trim();
                    String definition = String.valueOf(term.get("definition") == null ? "" : term.get("definition")).trim();
                    if (!name.isBlank()) {
                        groups.add(definition.isBlank() ? List.of(name) : List.of(name, definition));
                    }
                }
            }
            Object metricsRaw = catalog.get("metrics");
            if (metricsRaw instanceof List<?> metrics) {
                for (Object metricRaw : metrics) {
                    if (!(metricRaw instanceof Map<?, ?> metric)) {
                        continue;
                    }
                    LinkedHashSet<String> group = new LinkedHashSet<>();
                    addText(group, metric.get("title"));
                    addText(group, metric.get("table"));
                    addText(group, metric.get("schema") == null || metric.get("table") == null
                            ? null : metric.get("schema") + "." + metric.get("table"));
                    if (metric.get("aliases") instanceof List<?> aliases) {
                        for (Object alias : aliases) {
                            addText(group, alias);
                        }
                    }
                    if (!group.isEmpty()) {
                        groups.add(new ArrayList<>(group));
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // 语义目录暂不可用时仍使用内置别名。
        }
        return groups;
    }

    static List<String> expandKeys(String question, List<List<String>> groups) {
        LinkedHashSet<String> keys = new LinkedHashSet<>(AskExploreService.keywordsOf(question));
        String text = question == null ? "" : question.toLowerCase(Locale.ROOT);
        if (question != null) {
            String compact = question.replaceAll("[？?。，,！!；;：:\\s]", "");
            if (compact.length() >= 2 && compact.length() <= 24) {
                keys.add(compact);
            }
        }
        for (List<String> group : groups) {
            boolean hit = false;
            for (String alias : group) {
                if (alias != null && alias.length() >= 2 && text.contains(alias.toLowerCase(Locale.ROOT))) {
                    hit = true;
                    break;
                }
            }
            if (!hit) {
                continue;
            }
            for (String alias : group) {
                if (alias != null && !alias.isBlank() && alias.length() <= 32) {
                    keys.add(alias);
                }
            }
        }
        List<String> limited = new ArrayList<>(keys);
        return limited.size() > 12 ? new ArrayList<>(limited.subList(0, 12)) : limited;
    }

    static int scoreDoc(RetrieveDoc doc, String question, List<String> keys) {
        String haystack = ((doc.title == null ? "" : doc.title) + " " + (doc.body == null ? "" : doc.body))
                .toLowerCase(Locale.ROOT);
        String q = question == null ? "" : question.toLowerCase(Locale.ROOT);
        int score = 0;
        if (!q.isBlank() && haystack.contains(q) && q.length() >= 2) {
            score += 40;
        }
        for (String key : keys) {
            String token = key.toLowerCase(Locale.ROOT);
            if (token.length() < 2) {
                continue;
            }
            if (haystack.contains(token)) {
                score += token.length() >= 4 ? 22 : 14;
            }
        }
        double similar = trigramSimilarity(q, haystack);
        if (similar >= 0.18) {
            score += (int) Math.round(similar * 50);
        }
        if ("table".equals(doc.kind) && doc.extra.get("name") != null) {
            String name = String.valueOf(doc.extra.get("name")).toLowerCase(Locale.ROOT);
            for (String key : keys) {
                if (name.equals(key.toLowerCase(Locale.ROOT)) || name.endsWith("_" + key.toLowerCase(Locale.ROOT))) {
                    score = Math.max(score, 88);
                }
            }
        }
        return score;
    }

    static int exampleScore(String question, String example, List<String> keys) {
        String q = question == null ? "" : question.toLowerCase(Locale.ROOT);
        String e = example == null ? "" : example.toLowerCase(Locale.ROOT);
        int score = 0;
        if (!q.isBlank() && (q.equals(e) || e.contains(q) || q.contains(e))) {
            score += 60;
        }
        for (String key : keys) {
            if (key.length() >= 2 && e.contains(key.toLowerCase(Locale.ROOT))) {
                // Keep the same length-aware weighting as table scoring so a shared
                // identifier such as "in_bom" is enough to recall a similar example.
                score += key.length() >= 4 ? 14 : 12;
            }
        }
        score += (int) Math.round(trigramSimilarity(q, e) * 40);
        return score;
    }

    static double trigramSimilarity(String left, String right) {
        Set<String> a = trigrams(left);
        Set<String> b = trigrams(right);
        if (a.isEmpty() || b.isEmpty()) {
            return 0;
        }
        int overlap = 0;
        for (String item : a) {
            if (b.contains(item)) {
                overlap++;
            }
        }
        return (2.0 * overlap) / (a.size() + b.size());
    }

    static Set<String> trigrams(String text) {
        String normalized = normalize(text);
        Set<String> out = new LinkedHashSet<>();
        if (normalized.isBlank()) {
            return out;
        }
        if (normalized.length() < 3) {
            out.add(normalized);
            return out;
        }
        for (int i = 0; i <= normalized.length() - 3; i++) {
            out.add(normalized.substring(i, i + 3));
        }
        return out;
    }

    static String normalize(String text) {
        if (text == null) {
            return "";
        }
        return text.toLowerCase(Locale.ROOT).replaceAll("[^\\p{IsHan}a-z0-9_]+", "");
    }

    private void mergeTable(Map<String, Map<String, Object>> tables, RetrieveDoc doc, int score, String reason, Set<String> blocked) {
        String schema = String.valueOf(doc.extra.getOrDefault("schema", ""));
        String name = String.valueOf(doc.extra.getOrDefault("name", ""));
        if (schema.isBlank() || name.isBlank() || blocked(blocked, schema, name)) {
            return;
        }
        Map<String, Object> hit = tableHit(tables, schema, name, doc.extra.get("type"), doc.extra.get("comment"));
        bump(hit, score, reason);
    }

    private void mergeField(Map<String, Map<String, Object>> tables, RetrieveDoc doc, int score, Set<String> blocked) {
        String schema = String.valueOf(doc.extra.getOrDefault("schema", ""));
        String table = String.valueOf(doc.extra.getOrDefault("table", ""));
        String column = String.valueOf(doc.extra.getOrDefault("column", ""));
        if (schema.isBlank() || table.isBlank() || blocked(blocked, schema, table)) {
            return;
        }
        Map<String, Object> hit = tableHit(tables, schema, table, doc.extra.get("type"), doc.extra.get("tableComment"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> matched = (List<Map<String, Object>>) hit.get("matchedColumns");
        boolean exists = matched.stream().anyMatch(item -> column.equalsIgnoreCase(String.valueOf(item.get("name"))));
        if (!exists && matched.size() < 8 && !column.isBlank()) {
            Map<String, Object> field = new LinkedHashMap<>();
            field.put("name", column);
            field.put("comment", doc.extra.get("comment"));
            matched.add(field);
        }
        bump(hit, Math.max(score, 30), "检索索引·字段 " + column);
    }

    private static Map<String, Object> documentHit(RetrieveDoc doc, int score) {
        Map<String, Object> hit = new LinkedHashMap<>();
        hit.put("id", doc.extra.getOrDefault("id", doc.refKey));
        hit.put("title", doc.extra.getOrDefault("title", doc.title));
        hit.put("tags", doc.extra.get("tags"));
        hit.put("snippet", doc.extra.get("snippet"));
        hit.put("score", score);
        return hit;
    }

    private static Map<String, Object> glossaryHit(RetrieveDoc doc, int score) {
        Map<String, Object> hit = new LinkedHashMap<>();
        hit.put("term", doc.extra.getOrDefault("term", doc.title));
        hit.put("aliases", doc.extra.get("aliases"));
        hit.put("score", score);
        return hit;
    }

    private static Map<String, Object> tableHit(Map<String, Map<String, Object>> merged,
                                                String schema,
                                                String name,
                                                Object type,
                                                Object comment) {
        String key = (schema + "." + name).toLowerCase(Locale.ROOT);
        return merged.computeIfAbsent(key, ignored -> {
            Map<String, Object> hit = new LinkedHashMap<>();
            hit.put("schema", schema);
            hit.put("name", name);
            hit.put("type", type);
            hit.put("comment", comment);
            hit.put("score", 0);
            hit.put("reasons", new ArrayList<String>());
            hit.put("matchedColumns", new ArrayList<Map<String, Object>>());
            return hit;
        });
    }

    private static void bump(Map<String, Object> hit, int score, String reason) {
        hit.put("score", Math.max(scoreOf(hit), score));
        @SuppressWarnings("unchecked")
        List<String> reasons = (List<String>) hit.get("reasons");
        if (reason != null && !reason.isBlank() && !reasons.contains(reason) && reasons.size() < 6) {
            reasons.add(reason);
        }
    }

    private static boolean blocked(Set<String> blocked, String schema, String name) {
        if (blocked == null || blocked.isEmpty() || name == null || name.isBlank()) {
            return false;
        }
        String table = name.trim().toLowerCase(Locale.ROOT);
        if (schema != null && !schema.isBlank()) {
            // 仅匹配同 schema 的条目；裸表名条目是历史无 schema 的通配屏蔽。
            return blocked.contains((schema.trim() + "." + name).toLowerCase(Locale.ROOT))
                    || blocked.contains(table);
        }
        for (String item : blocked) {
            if (item.equals(table) || item.endsWith("." + table)) {
                return true;
            }
        }
        return false;
    }

    private Object[] docRow(long datasourceId, String kind, String refKey, String title, String body, Map<String, Object> extra) {
        String rawId = kind + ":" + datasourceId + ":" + refKey;
        String id = UUID.nameUUIDFromBytes(rawId.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString().replace("-", "");
        return new Object[]{id, datasourceId, kind, trim(refKey, 256), title, body, writeExtra(extra)};
    }

    private void insertBatch(List<Object[]> batch) {
        if (batch.isEmpty()) {
            return;
        }
        for (int start = 0; start < batch.size(); start += 400) {
            List<Object[]> chunk = batch.subList(start, Math.min(start + 400, batch.size()));
            jdbc.batchUpdate("""
                    INSERT INTO rs_ask_retrieve_doc (id, datasource_id, kind, ref_key, title, body, extra_json)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """, chunk);
        }
    }

    private Map<String, Object> readExtra(String json) {
        if (json == null || json.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            return mapper.readValue(json, new TypeReference<>() {
            });
        } catch (Exception ex) {
            return new LinkedHashMap<>();
        }
    }

    private String writeExtra(Map<String, Object> extra) {
        try {
            return mapper.writeValueAsString(extra == null ? Map.of() : extra);
        } catch (Exception ex) {
            return "{}";
        }
    }

    private static void addText(Set<String> group, Object value) {
        if (value == null) {
            return;
        }
        String text = String.valueOf(value).trim();
        if (!text.isBlank() && !"null".equals(text)) {
            group.add(text);
        }
    }

    private static int scoreOf(Map<String, Object> hit) {
        Object score = hit.get("score");
        return score instanceof Number number ? number.intValue() : 0;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static String trim(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    record RetrieveDoc(String kind, String refKey, String title, String body, Map<String, Object> extra) {
    }

    private record CachedIndex(List<RetrieveDoc> docs, long loadedAt) {
    }
}
