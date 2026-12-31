package com.reportstudio.ask;

import com.reportstudio.query.SchemaCatalogService;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

/**
 * 只读的语义绑定审计：列出配置字段的实际消费者、当前引用差异，以及可选的物理表/列校验。
 * 本服务不改变运行逻辑，用于阶段 0 的基线和阶段 1 修复前后的对比。
 */
@Service
public class SemanticBindingAuditService {
    private final SemanticAdminService semantic;
    private final SchemaCatalogService schemas;

    public SemanticBindingAuditService(SemanticAdminService semantic, SchemaCatalogService schemas) {
        this.semantic = semantic;
        this.schemas = schemas;
    }

    public Map<String, Object> audit(String version) {
        return audit(version, true);
    }

    public Map<String, Object> audit(String version, boolean checkSchema) {
        Map<String, Object> catalog = semantic.publishedCatalog(version);
        Map<String, Object> state = semantic.metadata();
        boolean draftDirty = Boolean.TRUE.equals(state.get("dirty"));

        List<Map<String, Object>> findings = new ArrayList<>();
        List<Map<String, Object>> metrics = listMaps(catalog.get("metrics"));
        Map<String, Object> glossary = map(catalog.get("glossary"));
        List<Map<String, Object>> terms = listMaps(glossary.get("terms"));
        Map<String, Object> aliasDoc = map(glossary.get("aliases"));
        Map<String, Object> glossaryMetricAliases = map(aliasDoc.get("metrics"));
        Map<String, Object> glossaryDimensionAliases = map(aliasDoc.get("dimensions"));
        List<Map<String, Object>> timePhrases = listMaps(glossary.get("time"));
        Map<String, Object> metadata = map(catalog.get("metadata"));
        List<Map<String, Object>> metadataTables = listMaps(metadata.get("tables"));

        Set<String> metricIds = new LinkedHashSet<>();
        for (Map<String, Object> metric : metrics) {
            metricIds.add(text(metric.get("id")));
        }

        List<String> unboundTerms = new ArrayList<>();
        int boundTerms = 0;
        List<Map<String, Object>> termDetails = new ArrayList<>();
        for (Map<String, Object> term : terms) {
            String name = text(term.get("term"));
            String metricId = text(term.get("metricId"));
            List<String> metricIdsOnTerm = strings(term.get("metricIds"));
            boolean bound = !metricId.isBlank() || !metricIdsOnTerm.isEmpty();
            if (bound) {
                boundTerms++;
            } else {
                unboundTerms.add(name);
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("term", name);
            item.put("definition", text(term.get("definition")));
            item.put("metricId", metricId);
            item.put("metricIds", metricIdsOnTerm);
            item.put("bound", bound);
            termDetails.add(item);
            if (!metricId.isBlank() && !metricIds.contains(metricId)) {
                addFinding(findings, "error", "GLOSSARY_TERM_TARGET_MISSING", name,
                        "业务术语指向不存在的指标：" + metricId);
            }
            for (String target : metricIdsOnTerm) {
                if (!metricIds.contains(target)) {
                    addFinding(findings, "error", "GLOSSARY_TERM_TARGET_MISSING", name,
                            "业务术语指向不存在的指标：" + target);
                }
            }
        }
        if (!unboundTerms.isEmpty()) {
            addFinding(findings, "warning", "GLOSSARY_TERMS_UNBOUND", "glossary.terms",
                    "业务术语未绑定任何指标或维度：" + unboundTerms.size() + " 条（"
                            + String.join("、", unboundTerms) + "）。当前服务端确定性链路不会据此定位指标。");
        }

        Map<String, Object> metricAliasExtras = new LinkedHashMap<>();
        int metricAliasExtraCount = 0;
        for (Map.Entry<String, Object> entry : glossaryMetricAliases.entrySet()) {
            String metricId = String.valueOf(entry.getKey());
            Map<String, Object> metric = metricById(metrics, metricId);
            if (metric == null) {
                addFinding(findings, "error", "GLOSSARY_ALIAS_TARGET_MISSING", metricId,
                        "业务语义指标别名指向不存在的指标：" + metricId);
                continue;
            }
            Set<String> extras = new LinkedHashSet<>(strings(entry.getValue()));
            extras.removeAll(strings(metric.get("aliases")));
            if (!extras.isEmpty()) {
                metricAliasExtras.put(metricId, new ArrayList<>(extras));
                metricAliasExtraCount += extras.size();
                addFinding(findings, "info", "GLOSSARY_ALIAS_NOT_IN_METRIC_DEFINITION", metricId,
                        "业务语义里的指标别名不在指标定义 aliases 中：" + String.join("、", extras)
                                + "。SemanticCatalog.metricAliases 已合并两侧别名；建议阶段 2 统一数据来源。");
            }
        }

        Map<String, Object> metadataTableByKey = new LinkedHashMap<>();
        for (Map<String, Object> table : metadataTables) {
            metadataTableByKey.put(tableKey(text(table.get("schema")), text(table.get("name"))), table);
        }
        Set<String> metricTableKeys = new LinkedHashSet<>();
        List<Map<String, Object>> metricDetails = new ArrayList<>();
        Set<String> missingMetadataTables = new LinkedHashSet<>();
        int metricsWithoutCompileSql = 0;
        for (Map<String, Object> metric : metrics) {
            String id = text(metric.get("id"));
            String schema = text(metric.get("schema"));
            String table = text(metric.get("table"));
            String key = tableKey(schema, table);
            metricTableKeys.add(key);
            boolean hasMetadata = metadataTableByKey.containsKey(key);
            if (!hasMetadata && !schema.isBlank() && !table.isBlank()) {
                missingMetadataTables.add(key);
            }
            boolean hasCompileSql = !text(metric.get("compileSql")).isBlank();
            if (!hasCompileSql) {
                metricsWithoutCompileSql++;
            }
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("id", id);
            detail.put("title", text(metric.get("title")));
            detail.put("schema", schema);
            detail.put("table", table);
            detail.put("periodKind", text(metric.get("periodKind")));
            detail.put("hasCompileSql", hasCompileSql);
            detail.put("hasLatestPeriodSql", !text(metric.get("latestPeriodSql")).isBlank());
            detail.put("aliasCount", strings(metric.get("aliases")).size());
            detail.put("sampleQuestionCount", strings(metric.get("sampleQuestions")).size());
            detail.put("glossaryAliasExtras", metricAliasExtras.getOrDefault(id, List.of()));
            detail.put("hasMetadataTable", hasMetadata);
            metricDetails.add(detail);
        }
        for (String key : missingMetadataTables) {
            addFinding(findings, "warning", "METRIC_TABLE_MISSING_FROM_METADATA", key,
                    "指标声明的物理表没有出现在 metadata.tables：" + key);
        }
        List<String> unreferencedMetadataTables = new ArrayList<>();
        List<Map<String, Object>> metadataTableList = new ArrayList<>();
        int governanceFieldCount = 0;
        for (Map<String, Object> table : metadataTables) {
            String schema = text(table.get("schema"));
            String name = text(table.get("name"));
            String key = tableKey(schema, name);
            if (!metricTableKeys.contains(key)) {
                unreferencedMetadataTables.add(key);
                addFinding(findings, "info", "METADATA_TABLE_UNREFERENCED", key,
                        "metadata.tables 中的表未被任何指标引用：" + key);
            }
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("schema", schema);
            detail.put("name", name);
            detail.put("tenantColumn", text(table.get("tenantColumn")));
            detail.put("periodColumn", text(table.get("periodColumn")));
            detail.put("snapshotColumn", text(table.get("snapshotColumn")));
            detail.put("periodKind", text(table.get("periodKind")));
            detail.put("sensitiveColumns", strings(table.get("sensitiveColumns")));
            metadataTableList.add(detail);
            if (!text(table.get("tenantColumn")).isBlank()
                    || !text(table.get("periodColumn")).isBlank()
                    || !text(table.get("snapshotColumn")).isBlank()
                    || !text(table.get("periodKind")).isBlank()
                    || !strings(table.get("sensitiveColumns")).isEmpty()) {
                governanceFieldCount++;
            }
        }
        if (governanceFieldCount > 0) {
            addFinding(findings, "warning", "METADATA_TABLE_FIELDS_PARTIAL", "metadata.tables",
                    governanceFieldCount + " 张表的 tenantColumn 与 sensitiveColumns 已接入探索校验/结果过滤；"
                            + "periodColumn / snapshotColumn / periodKind 仍未被查询/编译链路读取。");
        }

        boolean schemaChecked = false;
        List<String> missingPhysicalTables = new ArrayList<>();
        if (checkSchema) {
            schemaChecked = true;
            long datasourceId = number(metadata.get("defaultDatasourceId"), number(catalog.get("defaultDatasourceId"), 2));
            for (Map<String, Object> table : metadataTables) {
                String schema = text(table.get("schema"));
                String name = text(table.get("name"));
                String key = tableKey(schema, name);
                if (schema.isBlank() || name.isBlank()) {
                    continue;
                }
                try {
                    Map<String, Object> detail = schemas.table(datasourceId, schema, name);
                    Set<String> columns = new LinkedHashSet<>();
                    for (Map<String, Object> column : listMaps(detail.get("columns"))) {
                        String columnName = text(column.get("name"));
                        if (!columnName.isBlank()) {
                            columns.add(columnName.toLowerCase());
                        }
                    }
                    for (String field : List.of("tenantColumn", "periodColumn", "snapshotColumn")) {
                        String configured = text(table.get(field));
                        if (!configured.isBlank() && !columns.contains(configured.toLowerCase())) {
                            addFinding(findings, "error", "METADATA_TABLE_COLUMN_MISSING", key + "." + configured,
                                    "metadata.tables." + field + " 指向的列不存在：" + key + "." + configured);
                        }
                    }
                    for (String configured : strings(table.get("sensitiveColumns"))) {
                        if (!columns.contains(configured.toLowerCase())) {
                            addFinding(findings, "warning", "METADATA_TABLE_COLUMN_MISSING", key + "." + configured,
                                    "metadata.tables.sensitiveColumns 指向的列不存在：" + key + "." + configured);
                        }
                    }
                } catch (NoSuchElementException ex) {
                    missingPhysicalTables.add(key);
                    addFinding(findings, "error", "METADATA_TABLE_NOT_FOUND", key,
                            "metadata.tables 声明的物理表不存在：" + key);
                } catch (RuntimeException ex) {
                    addFinding(findings, "warning", "METADATA_TABLE_CHECK_FAILED", key,
                            "校验物理表失败：" + key + "：" + messageOf(ex));
                }
            }
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("metricCount", metrics.size());
        summary.put("glossaryTermCount", terms.size());
        summary.put("boundGlossaryTermCount", boundTerms);
        summary.put("unboundGlossaryTermCount", unboundTerms.size());
        summary.put("glossaryMetricAliasKeyCount", glossaryMetricAliases.size());
        summary.put("glossaryMetricAliasExtraCount", metricAliasExtraCount);
        summary.put("dimensionAliasKeyCount", glossaryDimensionAliases.size());
        summary.put("timePhraseCount", timePhrases.size());
        summary.put("metadataTableCount", metadataTables.size());
        summary.put("metricTableMissingFromMetadataCount", missingMetadataTables.size());
        summary.put("metadataTableUnreferencedCount", unreferencedMetadataTables.size());
        summary.put("metadataTableGovernanceFieldCount", governanceFieldCount);
        summary.put("metricWithoutCompileSqlCount", metricsWithoutCompileSql);
        summary.put("blockedTableCount", listSize(metadata.get("blockedTables")));
        summary.put("piiColumnCount", strings(metadata.get("piiColumns")).size());
        summary.put("schemaChecked", schemaChecked);
        summary.put("missingPhysicalTableCount", missingPhysicalTables.size());
        summary.put("findingCount", findings.size());
        summary.put("errorFindingCount", findings.stream().filter(f -> "error".equals(f.get("severity"))).count());
        summary.put("warningFindingCount", findings.stream().filter(f -> "warning".equals(f.get("severity"))).count());

        Map<String, Object> glossaryOut = new LinkedHashMap<>();
        glossaryOut.put("terms", termDetails);
        glossaryOut.put("metricAliasExtras", metricAliasExtras);
        glossaryOut.put("dimensionAliases", glossaryDimensionAliases);
        glossaryOut.put("time", timePhrases);

        Map<String, Object> metadataOut = new LinkedHashMap<>();
        metadataOut.put("defaultTenant", metadata.get("defaultTenant"));
        metadataOut.put("defaultDatasourceId", metadata.get("defaultDatasourceId"));
        metadataOut.put("defaultDateRange", metadata.get("defaultDateRange"));
        metadataOut.put("piiColumns", metadata.get("piiColumns"));
        metadataOut.put("blockedTableCount", listSize(metadata.get("blockedTables")));
        metadataOut.put("tables", metadataTableList);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("generatedAt", Instant.now().toString());
        out.put("auditVersion", "stage0-v1");
        out.put("semanticVersion", text(catalog.get("semanticVersion")));
        out.put("currentPublishedVersion", state.get("publishedVersion"));
        out.put("draftDirty", draftDirty);
        out.put("summary", summary);
        out.put("findings", findings);
        out.put("fields", fieldWiring());
        out.put("metrics", metricDetails);
        out.put("glossary", glossaryOut);
        out.put("metadata", metadataOut);
        return out;
    }

    public static List<Map<String, Object>> fieldWiring() {
        List<Map<String, Object>> out = new ArrayList<>();
        out.add(field("metric.id / title / aliases / sampleQuestions", "effective",
                "SemanticCatalog.score / AskIntentParser.matchMetric / Agent catalog",
                "服务端规则匹配和模型目录都读取这些字段。"));
        out.add(field("metric.formula", "effective",
                "MetricQueryCompiler caveats / Agent catalog",
                "用于口径说明和回答回挂，不参与 SQL 生成。"));
        out.add(field("metric.compileSql", "effective",
                "MetricQueryCompiler.compile → SQL 模板",
                "当前 15 个指标该字段均为空，实际依赖内置 switch 编译分支。"));
        out.add(field("metric.schema / table", "partial",
                "目录展示、检索/术语 boost；SQL 模板和内置分支不读取",
                "表字段是说明和提示，不是 SQL 绑定的强制来源。"));
        out.add(field("metric.periodKind", "stored_only",
                "仅目录展示、校验和 metadata 默认值推导",
                "运行时期次/日期策略由 AskIntentParser 与内置编译分支硬编码。"));
        out.add(field("glossary.terms", "partial",
                "AskRetrieveService.glossaryGroups / AskExploreService.applyGlossaryBoost",
                "term.metricId 存在时，SemanticCatalog.score 也会对对应指标加权；认证指标匹配已开始使用绑定术语。"));
        out.add(field("glossary.aliases.metrics", "effective",
                "SemanticCatalog.metricAliases / SemanticCatalog.score",
                "指标定义 aliases 与 glossary.aliases.metrics 合并参与匹配；旧 metric.aliases 仍保留用于输出。"));
        out.add(field("glossary.aliases.dimensions", "partial",
                "AskIntentParser.groupByFromGlossary",
                "按/各/维度/趋势/排名上下文使用 glossary 维度别名；旧关键词仍作为兼容兜底。"));
        out.add(field("glossary.time", "effective",
                "AskIntentParser.timeFromGlossary",
                "支持 current/latest/previous month、显式期次和显式月份；没有时间说法的查询沿用默认范围。"));
        out.add(field("metadata.defaultTenant / defaultDatasourceId / defaultDateRange", "effective",
                "AskQueryContext / AskIntentParser 默认日期 / Agent catalog",
                "默认租户、数据源与日期范围生效。"));
        out.add(field("metadata.blockedTables", "effective",
                "AskExploreService.published() / validate / search / preview / confirm",
                "服务端全量保留；发给模型的 compact 目录会剔除该列表。"));
        out.add(field("metadata.piiColumns", "effective",
                "AskExploreService.query 结果列过滤",
                "按结果列名过滤敏感字段。"));
        out.add(field("metadata.tables.tenantColumn", "effective",
                "AskExploreService.validateTenantScope",
                "探索 SQL 对 metadata 中已知表使用配置的租户列名（未配置时回退 tenant_id 探测）。"));
        out.add(field("metadata.tables.sensitiveColumns", "effective",
                "AskExploreService.query 结果列过滤",
                "与 metadata.piiColumns 合并后从探索查询结果中移除。"));
        out.add(field("metadata.tables.periodColumn / snapshotColumn / periodKind", "stored_only",
                "仅规范化、校验和页面展示",
                "MetricQueryCompiler 与 AskExploreService 尚未按这些字段生成或校验查询。"));
        return out;
    }

    private static Map<String, Object> field(String name, String status, String consumers, String note) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("field", name);
        out.put("status", status);
        out.put("consumers", consumers);
        out.put("note", note);
        return out;
    }

    private static Map<String, Object> metricById(List<Map<String, Object>> metrics, String id) {
        for (Map<String, Object> metric : metrics) {
            if (id.equals(text(metric.get("id")))) {
                return metric;
            }
        }
        return null;
    }

    private static String tableKey(String schema, String table) {
        return (schema == null ? "" : schema.trim().toLowerCase())
                + "." + (table == null ? "" : table.trim().toLowerCase());
    }

    private static void addFinding(List<Map<String, Object>> findings, String severity, String code,
                                   String target, String message) {
        Map<String, Object> finding = new LinkedHashMap<>();
        finding.put("severity", severity);
        finding.put("code", code);
        finding.put("target", target);
        finding.put("message", message);
        findings.add(finding);
    }

    private static int listSize(Object value) {
        return value instanceof List<?> list ? list.size() : 0;
    }

    private static List<String> strings(Object value) {
        List<String> out = new ArrayList<>();
        if (value instanceof Iterable<?> iterable) {
            for (Object item : iterable) {
                if (item != null) {
                    String text = String.valueOf(item).trim();
                    if (!text.isEmpty()) {
                        out.add(text);
                    }
                }
            }
        }
        return out;
    }

    private static List<Map<String, Object>> listMaps(Object value) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> raw) {
                    Map<String, Object> map = new LinkedHashMap<>();
                    raw.forEach((key, val) -> map.put(String.valueOf(key), val));
                    out.add(map);
                }
            }
        }
        return out;
    }

    private static Map<String, Object> map(Object value) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (value instanceof Map<?, ?> raw) {
            raw.forEach((key, val) -> out.put(String.valueOf(key), val));
        }
        return out;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static long number(Object value, long fallback) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return value == null || String.valueOf(value).isBlank()
                    ? fallback : Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private static String messageOf(Throwable ex) {
        return ex.getMessage() == null || ex.getMessage().isBlank()
                ? ex.getClass().getSimpleName() : ex.getMessage();
    }
}
