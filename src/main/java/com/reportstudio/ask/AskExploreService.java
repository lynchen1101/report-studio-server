package com.reportstudio.ask;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.reportstudio.crypto.PasswordCipher;
import com.reportstudio.model.Datasource;
import com.reportstudio.observability.AskMetrics;
import com.reportstudio.query.QueryResult;
import com.reportstudio.query.QueryService;
import com.reportstudio.query.SchemaCatalogService;
import com.reportstudio.repo.DatasourceRepository;
import com.reportstudio.sql.SqlGuard;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.util.TablesNamesFinder;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class AskExploreService {
    /**
     * Report Studio 已确认的 13 张运营报表物理表。报告查询只允许访问这些表，
     * 不允许回退到全库探索或文档中明确排除的临时表/外部依赖表。
     */
    private static final Set<String> REPORT_QUERY_TABLES = Set.of(
            "themetis_data.project_planning_summary_data",
            "themetis_data.project_planning_data",
            "themetis_data.mrp_business_jit_ok_rate",
            "themetis_data.mrp_business_pr_release_rate",
            "themetis_data.mrp_demand_plan_qty_adj_detail",
            "themetis_data.jit_dun_demand_plan_qty_adj_detail",
            "themetis_data.mrp_business_kpi_wave_rate",
            "themetis_data.mrp_business_delivery_complete_rate",
            "themetis_data.mrp_suggest_pr_detail_t",
            "themetis_data.scp_jit_planning_details_current_out",
            "themetis_data.mrp_material_receive_detail_t",
            "themetis_erp.erp_production_order",
            "themetis_erp.erp_production_order_component"
    );

    /**
     * APS 工作台/引擎输出所在的业务 schema。工作台直查可以访问这些 schema 下的表，
     * 不受 13 张运营报表表白名单限制，但仍必须通过只读、屏蔽表、租户和敏感列校验。
     */
    private static final Set<String> WORKBENCH_QUERY_SCHEMAS = Set.of(
            "themetis_data", "themetis_md", "themetis_erp", "themetis_scp"
    );
    private static final Pattern RUN_BATCH_TOKEN = Pattern.compile("(?i)\\brun_batch_id\\b");

    private final SemanticAdminService semantic;
    private final SchemaCatalogService schemas;
    private final QueryService queryService;
    private final DatasourceRepository datasources;
    private final PasswordCipher cipher;
    private final LlmClient llm;
    private final ObjectMapper mapper;
    private final AskRetrieveService retrieve;
    private final AskPreviewStore previews;
    private final AskMetrics metrics;
    private volatile String searchCacheKey = "";
    private volatile long searchCacheAt;
    private volatile Map<String, Object> searchCache;
    private final Map<String, Boolean> workbenchTenantCache = new ConcurrentHashMap<>();

    public AskExploreService(@Lazy SemanticAdminService semantic,
                             SchemaCatalogService schemas,
                             QueryService queryService,
                             DatasourceRepository datasources,
                             PasswordCipher cipher,
                             LlmClient llm,
                             ObjectMapper mapper,
                             AskRetrieveService retrieve,
                             AskPreviewStore previews,
                             AskMetrics metrics) {
        this.semantic = semantic;
        this.schemas = schemas;
        this.queryService = queryService;
        this.datasources = datasources;
        this.cipher = cipher;
        this.llm = llm;
        this.mapper = mapper;
        this.retrieve = retrieve;
        this.previews = previews;
        this.metrics = metrics;
    }

    public boolean canExplore() {
        return llm.enabled();
    }

    public List<Map<String, Object>> recalledExamples(String question) {
        PublishedMeta meta = published();
        return retrieve.recallExamples(question, meta.datasourceId, meta.tenantId);
    }

    public Map<String, Object> catalog() {
        PublishedMeta meta = published();
        Map<String, Object> catalog = schemas.catalog(meta.datasourceId);
        catalog.put("semanticVersion", meta.version);
        catalog.put("tenantId", meta.tenantId);
        catalog.put("blockedTables", meta.blocked);
        return catalog;
    }

    /**
     * 元数据管理页的 schema 列表：tableCount 只统计当前发布版本未屏蔽的表。
     * 同时返回 totalTableCount / blockedTableCount 供管理端展示说明。
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> metadataCatalog(long datasourceId) {
        Map<String, Object> catalog = schemas.catalog(datasourceId);
        Map<String, Object> published = semantic.publishedCatalog(AskQueryContext.version(null));
        Object metadataRaw = published.get("metadata");
        Map<String, Object> metadata = metadataRaw instanceof Map<?, ?> raw
                ? (Map<String, Object>) raw : Map.of();
        Set<String> blocked = blockedTables(metadata.get("blockedTables"), datasourceId);
        Object rawSchemas = catalog.get("schemas");
        if (rawSchemas instanceof List<?> schemaList) {
            for (Object item : schemaList) {
                if (!(item instanceof Map<?, ?> schema)) {
                    continue;
                }
                Map<String, Object> row = (Map<String, Object>) schema;
                String schemaName = String.valueOf(row.get("name"));
                int total = row.get("tableCount") instanceof Number number ? number.intValue() : 0;
                Object tablesRaw = schemas.tables(datasourceId, schemaName, "").get("tables");
                if (!(tablesRaw instanceof List<?> tables)) {
                    continue;
                }
                int allowed = 0;
                for (Object table : tables) {
                    if (table instanceof Map<?, ?> tableMap
                            && !isBlocked(blocked, schemaName, String.valueOf(tableMap.get("name")))) {
                        allowed++;
                    }
                }
                row.put("totalTableCount", total);
                row.put("blockedTableCount", Math.max(0, total - allowed));
                row.put("tableCount", allowed);
            }
        }
        return catalog;
    }

    public Map<String, Object> search(String query) {
        String keyword = query == null ? "" : query.trim();
        PublishedMeta meta = published();
        String cacheKey = keyword + "|" + meta.datasourceId + "|" + meta.tenantId + "|" + meta.version + "|" + meta.blocked;
        long now = System.currentTimeMillis();
        if (cacheKey.equals(searchCacheKey) && searchCache != null && now - searchCacheAt < 180_000) {
            return searchCache;
        }
        List<String> keys = keyword.isBlank() ? List.of() : keywordsOf(keyword);
        Map<String, Map<String, Object>> merged = new LinkedHashMap<>();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> schemaRows = (List<Map<String, Object>>) schemas.catalog(meta.datasourceId).get("schemas");
        if (keys.isEmpty()) {
            collectTableHits(meta, schemaRows, "", merged, 20);
        } else {
            for (String key : keys) {
                collectTableHits(meta, schemaRows, key, merged, scoreTableName(key));
                collectColumnHits(meta, key, merged);
            }
            applyGlossaryBoost(meta, keyword, keys, merged);
        }
        String retrieveMode = "keyword";
        List<Map<String, Object>> documents = List.of();
        List<Map<String, Object>> examples = List.of();
        List<Map<String, Object>> glossaryHits = List.of();
        if (!keyword.isBlank()) {
            try {
                Map<String, Object> retrieved = retrieve.search(keyword, meta.datasourceId, meta.tenantId, meta.blocked);
                mergeRetrievedTables(merged, retrieved, meta);
                @SuppressWarnings("unchecked")
                List<String> expanded = (List<String>) retrieved.getOrDefault("keywords", List.of());
                if (!expanded.isEmpty()) {
                    LinkedHashSet<String> combined = new LinkedHashSet<>(keys);
                    combined.addAll(expanded);
                    keys = new ArrayList<>(combined);
                    if (keys.size() > 12) {
                        keys = new ArrayList<>(keys.subList(0, 12));
                    }
                    for (String key : expanded) {
                        if (!keywordsOf(keyword).contains(key)) {
                            collectTableHits(meta, schemaRows, key, merged, scoreTableName(key));
                            collectColumnHits(meta, key, merged);
                        }
                    }
                }
                documents = castHits(retrieved.get("documents"));
                examples = castHits(retrieved.get("examples"));
                glossaryHits = castHits(retrieved.get("glossary"));
                retrieveMode = "index+keyword";
            } catch (RuntimeException ignored) {
                retrieveMode = "keyword";
            }
        }
        List<Map<String, Object>> hits = new ArrayList<>(merged.values());
        hits.sort((a, b) -> {
            int score = Integer.compare(scoreOf(b), scoreOf(a));
            if (score != 0) {
                return score;
            }
            int length = Integer.compare(String.valueOf(a.get("name")).length(), String.valueOf(b.get("name")).length());
            if (length != 0) {
                return length;
            }
            return String.valueOf(a.get("schema")).compareTo(String.valueOf(b.get("schema")));
        });
        if (hits.size() > 20) {
            hits = new ArrayList<>(hits.subList(0, 20));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("semanticVersion", meta.version);
        out.put("datasourceId", meta.datasourceId);
        out.put("tenantId", meta.tenantId);
        out.put("query", keyword);
        out.put("keywords", keys);
        out.put("tables", hits);
        out.put("documents", documents);
        out.put("examples", examples);
        out.put("glossary", glossaryHits);
        out.put("retrieveMode", retrieveMode);
        searchCacheKey = cacheKey;
        searchCacheAt = System.currentTimeMillis();
        searchCache = out;
        return out;
    }

    public Map<String, Object> tables(String schema, String query) {
        PublishedMeta meta = published();
        Map<String, Object> result = schemas.tables(meta.datasourceId, schema, query);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tables = (List<Map<String, Object>>) result.get("tables");
        result.put("tables", tables.stream().filter(item -> !meta.blocked(schema, String.valueOf(item.get("name")))).toList());
        result.put("semanticVersion", meta.version);
        result.put("tenantId", meta.tenantId);
        return result;
    }

    public Map<String, Object> table(String schema, String table) {
        PublishedMeta meta = published();
        if (meta.blocked(schema, table)) {
            throw new IllegalArgumentException("这张表已屏蔽，不能用于问数：" + schema + "." + table);
        }
        Map<String, Object> detail = schemas.table(meta.datasourceId, schema, table);
        detail.put("semanticVersion", meta.version);
        detail.put("tenantId", meta.tenantId);
        return detail;
    }

    public Map<String, Object> query(String sql, Map<String, String> params) {
        PublishedMeta meta = published();
        String checked = validateExplorationSql(sql, meta);
        return executeChecked(checked, params, meta);
    }

    /**
     * 按已收录运营报表知识生成并执行只读 SQL。与旧探索查询不同：不返回待确认预览，
     * 只允许访问已确认的 13 张表，并保留只读、租户和敏感列过滤等校验。
     */
    public Map<String, Object> queryReport(String sql, Map<String, String> params) {
        PublishedMeta meta = published();
        String checked = validateReportSql(sql, meta);
        Map<String, Object> out = executeChecked(checked, params, meta);
        out.put("kind", AnswerKind.REPORT_QUERY.value());
        out.put("matched", true);
        out.put("certified", false);
        out.put("conclusion", "已按已收录的运营报表知识执行只读查询，返回 " + out.get("rowCount") + " 行。");
        out.put("caveats", List.of(
                "这是报表知识驱动的统计查询，不等同于已发布语义指标认证查询。",
                "已在服务端校验：只读、仅限已收录的 13 张运营报表表、当前租户过滤。"
        ));
        return out;
    }

    /**
     * 直接查询 APS 工作台/引擎输出数据（如 themetis_data.pe_material_pegging）。
     * 与运营报表查询不同：不受 13 张报表表白名单限制，但只能访问工作台业务 schema，
     * 且必须保留只读、屏蔽表、当前租户、敏感列和行数限制。
     */
    public Map<String, Object> queryWorkbench(String sql, Map<String, String> params) {
        PublishedMeta meta = published();
        String checked = validateWorkbenchSql(sql, meta);
        Map<String, Object> out = executeChecked(checked, params, meta);
        out.put("kind", AnswerKind.WORKBENCH_QUERY.value());
        out.put("matched", true);
        out.put("certified", false);
        out.put("formula", "APS 工作台数据直查（只读）");
        out.put("conclusion", "已查询 APS 工作台数据，返回 " + out.get("rowCount") + " 行。");
        out.put("caveats", List.of(
                "这是 APS 工作台/引擎输出数据的直接只读查询，不等同于已发布语义指标认证查询。",
                "已在服务端校验：单条只读 SELECT、仅限 APS 工作台业务 schema、屏蔽表过滤、租户过滤、敏感列过滤；最多返回 200 行。"
        ));
        return out;
    }

    private String validateWorkbenchSql(String sql, PublishedMeta meta) {
        String checked = validateExplorationSql(sql, meta);
        Statement statement;
        List<String> tables;
        try {
            statement = CCJSqlParserUtil.parse(checked);
            tables = new TablesNamesFinder().getTableList(statement);
        } catch (Exception ex) {
            throw new IllegalArgumentException("SQL 无法解析：" + ex.getMessage());
        }
        if (tables.isEmpty()) {
            throw new IllegalArgumentException("工作台查询必须引用 APS 工作台业务表");
        }
        Set<String> requiredTenantColumns = new LinkedHashSet<>();
        for (String raw : tables) {
            String normalized = raw == null ? "" : raw.replace("\"", "").replace("`", "").trim().toLowerCase(Locale.ROOT);
            int dot = normalized.lastIndexOf('.');
            if (dot <= 0 || dot == normalized.length() - 1) {
                throw new IllegalArgumentException("工作台查询必须写全 schema.table：" + raw);
            }
            String schema = normalized.substring(0, dot);
            String table = normalized.substring(dot + 1);
            if (!WORKBENCH_QUERY_SCHEMAS.contains(schema)) {
                throw new IllegalArgumentException(
                        "工作台查询只能访问 APS 工作台业务表（themetis_data、themetis_md、themetis_erp、themetis_scp）：" + raw);
            }
            if ("themetis_data".equals(schema) && "pe_material_pegging".equals(table)
                    && !RUN_BATCH_TOKEN.matcher(statement.toString()).find()) {
                throw new IllegalArgumentException(
                        "查询 themetis_data.pe_material_pegging 必须先用 themetis_data.pe_run_batch 确定运行批次，并在 SQL 中按 run_batch_id 过滤");
            }
            String configured = meta.tenantColumn(schema, table);
            if (configured != null && !configured.isBlank()) {
                requiredTenantColumns.add(configured.toLowerCase(Locale.ROOT));
            } else if (workbenchHasTenantColumn(meta.datasourceId, schema, table)) {
                requiredTenantColumns.add("tenant_id");
            }
        }
        enforceTenantPredicates(statement, requiredTenantColumns, meta);
        return checked;
    }

    private boolean workbenchHasTenantColumn(long datasourceId, String schema, String table) {
        String key = datasourceId + "|" + schema + "." + table;
        return workbenchTenantCache.computeIfAbsent(key, ignored -> {
            Map<String, Object> detail;
            try {
                detail = schemas.table(datasourceId, schema, table);
            } catch (RuntimeException ex) {
                throw new IllegalArgumentException("无法读取表结构，不能执行工作台查询：" + schema + "." + table);
            }
            Object columnsRaw = detail == null ? null : detail.get("columns");
            if (!(columnsRaw instanceof List<?> columns)) {
                throw new IllegalArgumentException("无法读取表结构，不能执行工作台查询：" + schema + "." + table);
            }
            for (Object column : columns) {
                if (column instanceof Map<?, ?> map
                        && "tenant_id".equalsIgnoreCase(String.valueOf(map.get("name")))) {
                    return true;
                }
            }
            return false;
        });
    }

    private void enforceTenantPredicates(Statement statement, Set<String> requiredTenantColumns, PublishedMeta meta) {
        if (requiredTenantColumns.isEmpty()) {
            return;
        }
        String tenantId = meta.tenantId == null ? "" : meta.tenantId.trim();
        if (tenantId.isBlank()) {
            throw new IllegalArgumentException("工作台查询缺少租户上下文");
        }
        String rendered = maskNonTenantStrings(statement.toString(), tenantId);
        for (String column : requiredTenantColumns) {
            if (!tenantEqualsPattern(column, tenantId).matcher(rendered).find()
                    && !tenantEqualsReversedPattern(column, tenantId).matcher(rendered).find()) {
                throw new IllegalArgumentException("工作台 SQL 涉及带 " + column + " 的表，必须包含 "
                        + column + " = 当前租户 的过滤条件");
            }
        }
    }

    private Map<String, Object> executeChecked(String checked, Map<String, String> params, PublishedMeta meta) {
        Datasource source = datasources.findById(meta.datasourceId)
                .orElseThrow(() -> new IllegalArgumentException("数据源不存在"));
        QueryResult result = queryService.query(
                source.jdbcUrl(),
                source.username(),
                cipher.decrypt(source.passwordEnc()),
                source.driverClass(),
                checked,
                params == null ? Map.of() : params,
                200
        );
        List<String> columns = result.columns().stream().filter(column -> !meta.pii(column)).toList();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> row : result.rows()) {
            Map<String, Object> cleaned = new LinkedHashMap<>();
            for (String column : columns) {
                cleaned.put(column, row.get(column));
            }
            rows.add(cleaned);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("queryId", UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        out.put("sql", checked);
        out.put("columns", columns);
        out.put("rows", rows);
        out.put("rowCount", rows.size());
        out.put("truncated", result.truncated());
        out.put("tenantId", meta.tenantId);
        out.put("datasourceId", meta.datasourceId);
        out.put("semanticVersion", meta.version);
        out.put("certified", false);
        out.put("kind", AnswerKind.EXPLORATORY.value());
        return out;
    }

    private String validateReportSql(String sql, PublishedMeta meta) {
        String checked = validateExplorationSql(sql, meta);
        List<String> tables;
        try {
            Statement statement = CCJSqlParserUtil.parse(checked);
            tables = new TablesNamesFinder().getTableList(statement);
        } catch (Exception ex) {
            throw new IllegalArgumentException("SQL 无法解析：" + ex.getMessage());
        }
        if (tables.isEmpty()) {
            throw new IllegalArgumentException("报表查询必须引用已收录的运营报表表");
        }
        for (String raw : tables) {
            String normalized = raw == null ? "" : raw.replace("\"", "").replace("`", "").trim().toLowerCase(Locale.ROOT);
            int dot = normalized.lastIndexOf('.');
            if (dot <= 0 || dot == normalized.length() - 1
                    || !REPORT_QUERY_TABLES.contains(normalized)) {
                throw new IllegalArgumentException("报表查询只能访问已收录的 13 张运营报表表，且必须写全 schema.table："
                        + raw);
            }
        }
        return checked;
    }

    public Map<String, Object> preview(String sql) {
        PublishedMeta meta = published();
        String checked = validateExplorationSql(sql, meta);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("queryId", "");
        out.put("sql", checked);
        out.put("columns", List.of());
        out.put("rows", List.of());
        out.put("rowCount", 0);
        out.put("truncated", false);
        out.put("tenantId", meta.tenantId);
        out.put("datasourceId", meta.datasourceId);
        out.put("semanticVersion", meta.version);
        out.put("previewId", previews.create(checked, meta.version, meta.datasourceId, meta.tenantId));
        out.put("certified", false);
        out.put("matched", true);
        out.put("kind", AnswerKind.EXPLORATORY.value());
        out.put("needsSqlConfirm", true);
        out.put("conclusion", "已生成探索性只读 SQL，确认后才会执行查询。");
        out.put("caveats", List.of("这是探索性查询，结果未纳入已发布指标口径。确认前不会执行。"));
        return out;
    }

    public Map<String, Object> answer(String question, String semanticVersion) {
        return answer(question, semanticVersion, null, null);
    }

    public Map<String, Object> answer(String question, String semanticVersion, String schema, String tableName) {
        if (!llm.enabled()) {
            return null;
        }
        List<Map<String, Object>> described = new ArrayList<>();
        if (schema != null && !schema.isBlank() && tableName != null && !tableName.isBlank()) {
            described.add(table(schema, tableName));
        } else {
            Map<String, Object> found = search(question);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> hits = (List<Map<String, Object>>) found.get("tables");
            if (hits.isEmpty()) {
                found = search("");
                hits = (List<Map<String, Object>>) found.get("tables");
            }
            for (Map<String, Object> hit : hits.stream().limit(6).toList()) {
                described.add(table(String.valueOf(hit.get("schema")), String.valueOf(hit.get("name"))));
            }
        }
        PublishedMeta meta = published();
        List<Map<String, Object>> examples = retrieve.recallExamples(question, meta.datasourceId, meta.tenantId);
        String generated = llm.complete(
                """
                你是 Report Studio 问数助手。根据给定元数据生成一条只读 PostgreSQL SELECT。
                只输出 JSON：{"sql":"...","reason":"..."}。
                必须使用 schema.table，默认加上 tenant_id = %s（如果该表有 tenant_id）。
                不要查询已屏蔽表，不要写操作，不要 SELECT * 扫大表，明细必须 LIMIT 50。
                优先聚合统计，必须带过滤条件，避免无过滤全表扫描。统计对象、分子分母或时间范围不明确时不要猜测口径，直接返回 {"sql":"","reason":"need_clarify"}。
                如果提供了已确认问句-SQL 样例，优先参考相近样例的表和写法，但仍要按当前问题改写。
                """.formatted(meta.tenantId),
                "问题：" + question + "\n候选表结构：\n" + safeJson(described)
                        + (examples.isEmpty() ? "" : "\n已确认问句-SQL 样例：\n" + safeJson(examples))
        );
        String sql = extractSql(generated);
        if (sql == null) {
            return null;
        }
        try {
            Map<String, Object> pending = preview(sql);
            pending.put("question", question);
            pending.put("askedAt", Instant.now().toString());
            pending.put("llmEnabled", true);
            pending.put("semanticVersion", semanticVersion == null ? pending.get("semanticVersion") : semanticVersion);
            pending.put("formula", "语义层未覆盖，按数据源元数据生成只读 SQL");
            pending.put("conclusion", "已按数据源元数据生成只读 SQL。请确认后再执行查询。");
            if (!examples.isEmpty()) {
                pending.put("sqlExamples", examples);
            }
            return pending;
        } catch (RuntimeException ex) {
            return null;
        }
    }

    public Map<String, Object> confirm(String question, String sql, String semanticVersion, String previewId) {
        PublishedMeta meta = published();
        String checked = validateExplorationSql(sql, meta);
        if (!previews.consume(previewId, checked, meta.version, meta.datasourceId, meta.tenantId)) {
            throw new IllegalArgumentException("探索 SQL 预览已失效或不匹配，请重新生成 SQL 后再确认");
        }
        Map<String, Object> result = query(checked, Map.of());
        String conclusion = llm.enabled() ? llm.complete(
                "你是 Report Studio 问数助手。这是语义层未覆盖的探索性查询。只能根据 SQL 结果作答，不要编造数字。先给结论，再说明这不是已认证指标口径。",
                "问题：" + question + "\nSQL：" + sql + "\n结果：" + safeJson(result.get("rows"))
        ) : null;
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("queryId", result.get("queryId"));
        answer.put("question", question);
        answer.put("askedAt", Instant.now().toString());
        answer.put("matched", true);
        answer.put("certified", false);
        answer.put("kind", AnswerKind.EXPLORATORY.value());
        answer.put("llmEnabled", llm.enabled());
        answer.put("semanticVersion", semanticVersion == null ? result.get("semanticVersion") : semanticVersion);
        answer.put("tenantId", result.get("tenantId"));
        answer.put("datasourceId", result.get("datasourceId"));
        answer.put("formula", "语义层未覆盖，按数据源元数据生成只读 SQL");
        answer.put("sql", result.get("sql"));
        answer.put("columns", result.get("columns"));
        answer.put("rows", result.get("rows"));
        answer.put("rowCount", result.get("rowCount"));
        answer.put("truncated", result.get("truncated"));
        answer.put("needsSqlConfirm", false);
        answer.put("caveats", List.of("这是探索性查询，结果未纳入已发布指标口径。"));
        answer.put("conclusion", conclusion == null || conclusion.isBlank()
                ? "已按数据源元数据查出 " + result.get("rowCount") + " 行。详见下表。"
                : conclusion.trim());
        retrieve.saveExample(question, String.valueOf(result.get("sql")),
                number(result.get("datasourceId"), published().datasourceId),
                String.valueOf(result.get("tenantId")),
                firstTablePart(String.valueOf(result.get("sql")), true),
                firstTablePart(String.valueOf(result.get("sql")), false));
        searchCache = null;
        return answer;
    }

    public Map<String, Object> guide(String question, String semanticVersion) {
        return guide(question, semanticVersion, null, null);
    }

    public Map<String, Object> guide(String question, String semanticVersion, String schema, String tableName) {
        String asked = question == null ? "" : question.trim();
        Map<String, Object> found = search(asked);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tables = (List<Map<String, Object>>) found.getOrDefault("tables", List.of());
        @SuppressWarnings("unchecked")
        List<String> keywords = (List<String>) found.getOrDefault("keywords", List.of());
        List<Map<String, Object>> options = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        text.append("已发布指标里没有可以直接套用的口径，我已经按");
        if (keywords.isEmpty()) {
            text.append("问题原文");
        } else {
            text.append("“").append(String.join("、", keywords.stream().limit(6).toList())).append("”");
        }
        text.append("检索了数据源元数据。\n\n");
        if (tables.isEmpty()) {
            text.append("当前没有检索到接近的表。\n\n");
        } else {
            text.append("比较接近的对象有：\n");
            for (Map<String, Object> table : tables.stream().limit(4).toList()) {
                String hitSchema = String.valueOf(table.get("schema"));
                String hitName = String.valueOf(table.get("name"));
                String comment = table.get("comment") == null ? "" : String.valueOf(table.get("comment")).trim();
                text.append("- `").append(hitSchema).append('.').append(hitName).append('`');
                if (!comment.isBlank()) {
                    text.append("：").append(comment.length() > 80 ? comment.substring(0, 80) + "…" : comment);
                }
                text.append('\n');
                if (options.size() < 4 && scoreOf(table) >= 30) {
                    Map<String, Object> option = new LinkedHashMap<>();
                    option.put("type", "table");
                    option.put("id", hitSchema + "." + hitName);
                    option.put("schema", hitSchema);
                    option.put("name", hitName);
                    option.put("title", hitSchema + "." + hitName);
                    option.put("subtitle", comment.isBlank() ? "按这张表继续查" : comment);
                    options.add(option);
                }
            }
            text.append('\n');
        }
        boolean selected = schema != null && !schema.isBlank() && tableName != null && !tableName.isBlank();
        boolean chart = asked.contains("图");
        if (selected) {
            options.clear();
            text.append("已选定统计对象 `").append(schema).append('.').append(tableName).append("`。\n\n");
            text.append(chart ? "要做成图表，还需要确认这几件事：\n" : "还需要确认这几件事，我再继续查：\n");
            text.append("1. 分子和分母怎么定义，例如欠料任务令数 / 任务令总数，或欠料数量 / 需求数量。\n");
            text.append("2. 时间范围是本期、某一天，还是按日、按周看趋势。\n");
            text.append("3. 图表或结果按什么拆开，例如组织、物料、任务令，或只看一个汇总数。\n");
            text.append("直接回复这三项即可。\n");
        } else {
            text.append(chart ? "要做成图表，请先确认这几件事：\n" : "请先确认这几件事，我再继续查：\n");
            text.append("1. 统计对象是上面哪一张表，或补充业务对象名称。\n");
            text.append("2. 分子和分母怎么定义，例如欠料任务令数 / 任务令总数，或欠料数量 / 需求数量。\n");
            text.append("3. 时间范围是本期、某一天，还是按日、按周看趋势。\n");
            text.append("4. 图表或结果按什么拆开，例如组织、物料、任务令，或只看一个汇总数。\n");
        }
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("queryId", "");
        answer.put("question", asked);
        answer.put("askedAt", Instant.now().toString());
        answer.put("matched", false);
        answer.put("certified", false);
        answer.put("kind", options.isEmpty() ? AnswerKind.NOT_FOUND.value() : AnswerKind.CLARIFICATION.value());
        answer.put("explorationAvailable", llm.enabled());
        answer.put("needsClarification", !options.isEmpty());
        answer.put("semanticVersion", semanticVersion == null || semanticVersion.isBlank()
                ? found.get("semanticVersion") : semanticVersion);
        answer.put("tenantId", found.get("tenantId"));
        answer.put("conclusion", text.toString().trim());
        answer.put("clarifications", options);
        answer.put("keywords", keywords);
        return answer;
    }

    private void validateTenantScope(String sql, PublishedMeta meta) {
        Statement statement;
        try {
            statement = CCJSqlParserUtil.parse(sql);
        } catch (Exception ex) {
            throw new IllegalArgumentException("SQL 无法解析：" + ex.getMessage());
        }
        List<String> tables = new TablesNamesFinder().getTableList(statement);
        if (tables.isEmpty()) {
            return;
        }
        Set<String> tenantTables = new HashSet<>();
        for (Map<String, Object> column : schemas.listColumns(meta.datasourceId)) {
            if (!"tenant_id".equalsIgnoreCase(String.valueOf(column.get("column")))) {
                continue;
            }
            String schema = column.get("schema") == null ? "" : String.valueOf(column.get("schema")).toLowerCase(Locale.ROOT);
            String table = column.get("table") == null ? "" : String.valueOf(column.get("table")).toLowerCase(Locale.ROOT);
            if (!table.isBlank()) {
                tenantTables.add(table);
                if (!schema.isBlank()) {
                    tenantTables.add(schema + "." + table);
                }
            }
        }
        Set<String> requiredTenantColumns = new LinkedHashSet<>();
        for (String raw : tables) {
            String normalized = raw.replace("\"", "").replace("`", "").toLowerCase(Locale.ROOT);
            int dot = normalized.lastIndexOf('.');
            String schemaName = dot >= 0 ? normalized.substring(0, dot) : "";
            String tableName = dot >= 0 ? normalized.substring(dot + 1) : normalized;
            String configured = meta.tenantColumn(schemaName, tableName);
            if (configured != null && !configured.isBlank()) {
                requiredTenantColumns.add(configured.toLowerCase(Locale.ROOT));
            } else if (tenantTables.contains(normalized)
                    || tenantTables.contains(tableName)) {
                requiredTenantColumns.add("tenant_id");
            }
        }
        if (requiredTenantColumns.isEmpty()) {
            return;
        }
        String tenantId = meta.tenantId == null ? "" : meta.tenantId.trim();
        if (tenantId.isBlank()) {
            throw new IllegalArgumentException("探索 SQL 缺少租户上下文");
        }
        String rendered = maskNonTenantStrings(statement.toString(), tenantId);
        for (String column : requiredTenantColumns) {
            if (!tenantEqualsPattern(column, tenantId).matcher(rendered).find()
                    && !tenantEqualsReversedPattern(column, tenantId).matcher(rendered).find()) {
                throw new IllegalArgumentException("探索 SQL 涉及带 " + column + " 的表，必须包含 "
                        + column + " = 当前租户 的过滤条件");
            }
        }
    }

    private String validateExplorationSql(String sql, PublishedMeta meta) {
        try {
            String checked = SqlGuard.validateForAsk(sql);
            rejectBlockedTables(checked, meta);
            validateTenantScope(checked, meta);
            return checked;
        } catch (IllegalArgumentException ex) {
            metrics.increment("ask.sql.rejected");
            throw ex;
        }
    }

    private static Pattern tenantEqualsPattern(String tenantColumn, String tenantId) {
        String column = "(?:(?:[a-z_][a-z0-9_]*)\\.)?" + Pattern.quote(tenantColumn);
        String value = "'?" + Pattern.quote(tenantId) + "'?";
        return Pattern.compile(
                "(?is)(?:cast\\s*\\(\\s*)?" + column
                        + "\\s*(?:as\\s+[a-z0-9_]+\\s*\\))?\\s*=\\s*(?:cast\\s*\\(\\s*)?" + value
        );
    }

    private static Pattern tenantEqualsReversedPattern(String tenantColumn, String tenantId) {
        String column = "(?:(?:[a-z_][a-z0-9_]*)\\.)?" + Pattern.quote(tenantColumn);
        String value = "'?" + Pattern.quote(tenantId) + "'?";
        return Pattern.compile(
                "(?is)(?:cast\\s*\\(\\s*)?" + value
                        + "\\s*\\)?\\s*=\\s*(?:cast\\s*\\(\\s*)?" + column + "\\b"
        );
    }

    private static String maskNonTenantStrings(String sql, String tenantId) {
        Matcher matcher = Pattern.compile("'(?:''|[^'])*'").matcher(sql);
        StringBuffer out = new StringBuffer();
        while (matcher.find()) {
            String literal = matcher.group();
            String content = literal.substring(1, literal.length() - 1).replace("''", "'");
            String replacement = content.equals(tenantId) || content.matches("\\d+") ? literal : "''";
            matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private void rejectBlockedTables(String sql, PublishedMeta meta) {
        try {
            Statement statement = CCJSqlParserUtil.parse(sql);
            List<String> tables = new TablesNamesFinder().getTableList(statement);
            for (String table : tables) {
                String raw = table.replace("\"", "");
                String schema = "";
                String name = raw;
                int dot = raw.lastIndexOf('.');
                if (dot > 0) {
                    schema = raw.substring(0, dot);
                    name = raw.substring(dot + 1);
                }
                if (meta.blocked(schema, name)) {
                    throw new IllegalArgumentException("SQL 使用了已屏蔽的表：" + raw);
                }
            }
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalArgumentException("SQL 无法解析：" + ex.getMessage());
        }
    }

    private PublishedMeta published() {
        String requestedVersion = AskQueryContext.version(null);
        Map<String, Object> catalog = semantic.publishedCatalog(requestedVersion);
        @SuppressWarnings("unchecked")
        Map<String, Object> metadata = (Map<String, Object>) catalog.getOrDefault("metadata", Map.of());
        long datasourceId = AskQueryContext.datasource(number(catalog.get("defaultDatasourceId"), number(metadata.get("defaultDatasourceId"), 2)));
        String tenantId = AskQueryContext.tenant(String.valueOf(catalog.getOrDefault("defaultTenant", metadata.getOrDefault("defaultTenant", "100008"))));
        String version = String.valueOf(catalog.getOrDefault("semanticVersion", ""));
        Set<String> blocked = blockedTables(metadata.get("blockedTables"), datasourceId);
        Set<String> pii = new LinkedHashSet<>();
        Object piiRaw = metadata.get("piiColumns");
        if (piiRaw instanceof List<?> list) {
            for (Object item : list) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    pii.add(String.valueOf(item).toLowerCase(Locale.ROOT));
                }
            }
        }
        Map<String, String> tenantColumns = new LinkedHashMap<>();
        Object tablesRaw = metadata.get("tables");
        if (tablesRaw instanceof List<?> tables) {
            for (Object item : tables) {
                if (!(item instanceof Map<?, ?> table)) {
                    continue;
                }
                String schema = String.valueOf(table.get("schema") == null ? "" : table.get("schema")).trim().toLowerCase(Locale.ROOT);
                String name = String.valueOf(table.get("name") == null ? "" : table.get("name")).trim().toLowerCase(Locale.ROOT);
                if (name.isBlank()) {
                    continue;
                }
                Object sensitiveRaw = table.get("sensitiveColumns");
                if (sensitiveRaw instanceof List<?> list) {
                    for (Object column : list) {
                        if (column != null && !String.valueOf(column).isBlank()) {
                            pii.add(String.valueOf(column).toLowerCase(Locale.ROOT));
                        }
                    }
                }
                String tenantColumn = String.valueOf(table.get("tenantColumn") == null ? "" : table.get("tenantColumn")).trim();
                if (!tenantColumn.isBlank()) {
                    tenantColumns.put(schema + "." + name, tenantColumn);
                    tenantColumns.putIfAbsent(name, tenantColumn);
                }
            }
        }
        return new PublishedMeta(version, datasourceId, tenantId, blocked, pii, tenantColumns);
    }

    private static Set<String> blockedTables(Object blockedRaw, long datasourceId) {
        Set<String> blocked = new LinkedHashSet<>();
        if (!(blockedRaw instanceof List<?> list)) {
            return blocked;
        }
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                Object rawDatasource = map.get("datasourceId");
                if (rawDatasource != null && !String.valueOf(rawDatasource).isBlank()) {
                    long itemDatasource = number(rawDatasource, -1);
                    if (itemDatasource > 0 && itemDatasource != datasourceId) {
                        continue;
                    }
                }
                String schema = String.valueOf(map.get("schema") == null ? "" : map.get("schema"));
                String name = String.valueOf(map.get("name") == null ? "" : map.get("name"));
                if (!name.isBlank()) {
                    if (schema.isBlank()) {
                        // 兼容历史无 schema 的条目：作为通配屏蔽保留。
                        blocked.add(name.toLowerCase(Locale.ROOT));
                    } else {
                        blocked.add((schema + "." + name).toLowerCase(Locale.ROOT));
                    }
                }
            }
        }
        return blocked;
    }

    static boolean isBlocked(Set<String> blocked, String schema, String name) {
        if (blocked == null || blocked.isEmpty() || name == null || name.isBlank()) {
            return false;
        }
        String table = name.trim().toLowerCase(Locale.ROOT);
        if (schema != null && !schema.isBlank()) {
            return blocked.contains((schema.trim() + "." + name).toLowerCase(Locale.ROOT))
                    || blocked.contains(table);
        }
        // 未带 schema 的 SQL 表名无法确定实际落点，保守按任意 schema 的同名屏蔽处理。
        for (String item : blocked) {
            if (item.equals(table) || item.endsWith("." + table)) {
                return true;
            }
        }
        return false;
    }

    private String extractSql(String content) {
        if (content == null || content.isBlank()) {
            return null;
        }
        try {
            int start = content.indexOf('{');
            int end = content.lastIndexOf('}');
            if (start >= 0 && end > start) {
                JsonNode node = mapper.readTree(content.substring(start, end + 1));
                String sql = node.path("sql").asText("");
                return sql.isBlank() ? null : sql;
            }
        } catch (Exception ignored) {
            // 模型偶尔直接返回 SQL。
        }
        String trimmed = content.trim();
        return trimmed.toLowerCase(Locale.ROOT).startsWith("select") || trimmed.toLowerCase(Locale.ROOT).startsWith("with")
                ? trimmed
                : null;
    }

    static List<String> keywordsOf(String question) {
        if (question == null || question.isBlank()) {
            return List.of();
        }
        String text = question.replaceAll("[？?。，,！!；;：:]", " ").trim();
        LinkedHashSet<String> keys = new LinkedHashSet<>();
        java.util.regex.Matcher latin = java.util.regex.Pattern.compile("[A-Za-z_][A-Za-z0-9_$.]{1,}").matcher(text);
        while (latin.find()) {
            String token = latin.group();
            int dot = token.lastIndexOf('.');
            String name = dot >= 0 ? token.substring(dot + 1) : token;
            if (name.length() >= 2 && !GENERIC_WORDS.contains(name.toLowerCase(Locale.ROOT))) {
                keys.add(name);
            }
        }
        String chinese = text.replaceAll("[A-Za-z0-9_$.]+", " ");
        boolean fragmentHit = false;
        for (String fragment : DOMAIN_FRAGMENTS) {
            if (text.contains(fragment)) {
                keys.add(fragment);
                fragmentHit = true;
            }
        }
        for (String stop : STOP_WORDS) {
            chinese = chinese.replace(stop, " ");
        }
        if (!fragmentHit) {
            for (String part : chinese.split("\\s+")) {
                String token = part.trim();
                if (token.length() >= 2 && token.length() <= 12 && !GENERIC_WORDS.contains(token)) {
                    keys.add(token);
                }
            }
        }
        if (keys.isEmpty()) {
            String fallback = text.length() > 20 ? text.substring(0, 20) : text;
            if (!fallback.isBlank()) {
                keys.add(fallback);
            }
        }
        List<String> limited = new ArrayList<>(keys);
        return limited.size() > 4 ? new ArrayList<>(limited.subList(0, 4)) : limited;
    }

    private void collectTableHits(PublishedMeta meta,
                                  List<Map<String, Object>> schemaRows,
                                  String keyword,
                                  Map<String, Map<String, Object>> merged,
                                  int baseScore) {
        for (Map<String, Object> schema : schemaRows) {
            String schemaName = String.valueOf(schema.get("name"));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> tables = (List<Map<String, Object>>) schemas.tables(meta.datasourceId, schemaName, keyword).get("tables");
            for (Map<String, Object> table : tables) {
                String name = String.valueOf(table.get("name"));
                if (meta.blocked(schemaName, name)) {
                    continue;
                }
                if (keyword.isBlank() && (table.get("comment") == null || String.valueOf(table.get("comment")).isBlank())) {
                    continue;
                }
                Map<String, Object> hit = tableHit(merged, schemaName, name, table.get("type"), table.get("comment"));
                int score = keyword.isBlank() ? 10 : tableScore(name, table.get("comment"), keyword, baseScore);
                bump(hit, score, keyword.isBlank() ? "目录" : "表名或表注释");
            }
        }
    }

    private void collectColumnHits(PublishedMeta meta, String keyword, Map<String, Map<String, Object>> merged) {
        for (Map<String, Object> column : schemas.searchColumns(meta.datasourceId, keyword)) {
            String schemaName = String.valueOf(column.get("schema"));
            String tableName = String.valueOf(column.get("table"));
            if (meta.blocked(schemaName, tableName)) {
                continue;
            }
            Map<String, Object> hit = tableHit(merged, schemaName, tableName, column.get("type"), column.get("tableComment"));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> matched = (List<Map<String, Object>>) hit.get("matchedColumns");
            Map<String, Object> field = new LinkedHashMap<>();
            field.put("name", column.get("column"));
            field.put("comment", column.get("comment"));
            boolean exists = matched.stream().anyMatch(item -> String.valueOf(item.get("name")).equalsIgnoreCase(String.valueOf(column.get("column"))));
            if (!exists && matched.size() < 8) {
                matched.add(field);
            }
            String columnName = String.valueOf(column.get("column"));
            int score = columnName.equalsIgnoreCase(keyword) ? 42 : 30;
            if (column.get("comment") != null && String.valueOf(column.get("comment")).toLowerCase(Locale.ROOT).contains(keyword.toLowerCase(Locale.ROOT))) {
                score = Math.max(score, 34);
            }
            bump(hit, score, "字段 " + columnName);
        }
    }

    private void applyGlossaryBoost(PublishedMeta meta, String question, List<String> keys, Map<String, Map<String, Object>> merged) {
        Map<String, Object> catalog = semantic.publishedCatalog(meta.version);
        Object glossaryRaw = catalog.get("glossary");
        if (!(glossaryRaw instanceof Map<?, ?> glossary)) {
            return;
        }
        Object termsRaw = glossary.get("terms");
        if (!(termsRaw instanceof List<?> terms)) {
            return;
        }
        String q = question.toLowerCase(Locale.ROOT);
        for (Object item : terms) {
            if (!(item instanceof Map<?, ?> term)) {
                continue;
            }
            String name = String.valueOf(term.get("term") == null ? "" : term.get("term"));
            String definition = String.valueOf(term.get("definition") == null ? "" : term.get("definition"));
            boolean hit = (!name.isBlank() && q.contains(name.toLowerCase(Locale.ROOT)))
                    || keys.stream().anyMatch(key -> name.toLowerCase(Locale.ROOT).contains(key.toLowerCase(Locale.ROOT))
                    || definition.toLowerCase(Locale.ROOT).contains(key.toLowerCase(Locale.ROOT)));
            if (!hit) {
                continue;
            }
            String metricId = String.valueOf(term.get("metricId") == null ? "" : term.get("metricId"));
            if (metricId.isBlank()) {
                continue;
            }
            Object metricsRaw = catalog.get("metrics");
            if (!(metricsRaw instanceof List<?> metrics)) {
                continue;
            }
            for (Object metricRaw : metrics) {
                if (!(metricRaw instanceof Map<?, ?> metric) || !metricId.equals(String.valueOf(metric.get("id")))) {
                    continue;
                }
                String schemaName = String.valueOf(metric.get("schema") == null ? "" : metric.get("schema"));
                String tableName = String.valueOf(metric.get("table") == null ? "" : metric.get("table"));
                if (schemaName.isBlank() || tableName.isBlank() || meta.blocked(schemaName, tableName)) {
                    continue;
                }
                Map<String, Object> table = tableHit(merged, schemaName, tableName, "TABLE", metric.get("title"));
                bump(table, 36, "术语 " + name);
            }
        }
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
        if ((hit.get("comment") == null || String.valueOf(hit.get("comment")).isBlank()) && hit.get("name") != null) {
            // keep existing comment
        }
    }

    private static int tableScore(String name, Object comment, String keyword, int baseScore) {
        String table = name == null ? "" : name.toLowerCase(Locale.ROOT);
        String key = keyword.toLowerCase(Locale.ROOT);
        int score = baseScore;
        if (table.equals(key)) {
            score = 100;
        } else if (table.equals(key) || table.endsWith("_" + key)) {
            score = 88;
        } else if (table.contains(key)) {
            score = Math.max(baseScore, 70);
        } else if (comment != null && String.valueOf(comment).toLowerCase(Locale.ROOT).contains(key)) {
            score = Math.max(baseScore, 48);
        }
        if (table.endsWith("_tmp") || table.endsWith("_temp") || table.contains("_tmp_") || table.contains("compression")) {
            score -= 18;
        }
        return score;
    }

    private static int scoreTableName(String key) {
        return key != null && key.length() >= 3 ? 55 : 40;
    }

    private static int scoreOf(Map<String, Object> hit) {
        Object score = hit.get("score");
        return score instanceof Number number ? number.intValue() : 0;
    }

    private void mergeRetrievedTables(Map<String, Map<String, Object>> merged, Map<String, Object> retrieved, PublishedMeta meta) {
        for (Map<String, Object> table : castHits(retrieved.get("tables"))) {
            String schemaName = String.valueOf(table.get("schema"));
            String name = String.valueOf(table.get("name"));
            if (meta.blocked(schemaName, name)) {
                continue;
            }
            Map<String, Object> hit = tableHit(merged, schemaName, name, table.get("type"), table.get("comment"));
            bump(hit, scoreOf(table), "检索索引");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> matched = (List<Map<String, Object>>) hit.get("matchedColumns");
            for (Map<String, Object> column : castHits(table.get("matchedColumns"))) {
                boolean exists = matched.stream().anyMatch(item -> String.valueOf(item.get("name"))
                        .equalsIgnoreCase(String.valueOf(column.get("name"))));
                if (!exists && matched.size() < 8) {
                    matched.add(column);
                }
            }
            for (Object reason : table.get("reasons") instanceof List<?> list ? list : List.of()) {
                bump(hit, scoreOf(hit), String.valueOf(reason));
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> castHits(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> hits = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                hits.add((Map<String, Object>) map);
            }
        }
        return hits;
    }

    private static String firstTablePart(String sql, boolean schema) {
        if (sql == null || sql.isBlank()) {
            return null;
        }
        try {
            Statement statement = CCJSqlParserUtil.parse(sql);
            List<String> tables = new TablesNamesFinder().getTableList(statement);
            if (tables.isEmpty()) {
                return null;
            }
            String raw = tables.get(0).replace("\"", "");
            int dot = raw.lastIndexOf('.');
            if (schema) {
                return dot > 0 ? raw.substring(0, dot) : null;
            }
            return dot > 0 ? raw.substring(dot + 1) : raw;
        } catch (Exception ex) {
            return null;
        }
    }

    private static final Set<String> STOP_WORDS = Set.of(
            "有多少条", "有多少", "多少条", "是多少", "请问", "帮我查", "帮我", "查询一下", "查询",
            "一下", "什么", "哪些", "怎么", "如何", "看看", "统计", "分别", "以及", "还有",
            "我想", "做一个", "做一张", "图表", "画图"
    );
    private static final List<String> DOMAIN_FRAGMENTS = List.of(
            "任务令", "齐套率", "欠齐套率", "时欠", "欠齐套", "齐套", "欠料", "缺料",
            "未完工", "在制工单", "工单", "供需匹配"
    );
    private static final Set<String> GENERIC_WORDS = Set.of(
            "数量", "条数", "记录", "数据", "表", "the", "and", "for", "select", "from", "where"
    );

    private String safeJson(Object value) {
        try {
            String json = mapper.writeValueAsString(value);
            return json.length() > 6000 ? json.substring(0, 6000) : json;
        } catch (Exception ex) {
            return String.valueOf(value);
        }
    }

    private static long number(Object value, long fallback) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return value == null ? fallback : Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private record PublishedMeta(String version, long datasourceId, String tenantId, Set<String> blocked,
                                 Set<String> pii, Map<String, String> tenantColumns) {
        boolean blocked(String schema, String name) {
            return isBlocked(blocked, schema, name);
        }

        boolean pii(String column) {
            return column != null && pii.contains(column.toLowerCase(Locale.ROOT));
        }

        String tenantColumn(String schema, String table) {
            String name = table == null ? "" : table.trim().toLowerCase(Locale.ROOT);
            if (name.isBlank()) {
                return null;
            }
            if (schema != null && !schema.isBlank()) {
                String configured = tenantColumns.get(schema.trim().toLowerCase(Locale.ROOT) + "." + name);
                if (configured != null) {
                    return configured;
                }
            }
            return tenantColumns.get(name);
        }
    }
}
