package com.reportstudio.ask;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class SemanticDocuments {
    private SemanticDocuments() {
    }

    static ObjectNode normalizeGlossary(ObjectMapper mapper, JsonNode raw, List<JsonNode> metrics) {
        ObjectNode glossary = mapper.createObjectNode();
        ArrayNode terms = glossary.putArray("terms");
        if (raw != null && raw.isArray()) {
            for (JsonNode item : raw) {
                terms.add(termNode(mapper, item));
            }
        } else if (raw != null && raw.isObject()) {
            for (JsonNode item : raw.path("terms")) {
                terms.add(termNode(mapper, item));
            }
        }
        if (terms.isEmpty()) {
            defaultTerms().forEach(terms::add);
        }

        ObjectNode aliases = glossary.putObject("aliases");
        ObjectNode metricAliases = aliases.putObject("metrics");
        ObjectNode dimensionAliases = aliases.putObject("dimensions");
        JsonNode rawAliases = raw != null && raw.isObject() ? raw.path("aliases") : mapper.missingNode();
        if (rawAliases.path("metrics").isObject()) {
            rawAliases.path("metrics").fields().forEachRemaining(entry ->
                    metricAliases.set(entry.getKey(), copyStrings(mapper, entry.getValue())));
        }
        if (rawAliases.path("dimensions").isObject()) {
            rawAliases.path("dimensions").fields().forEachRemaining(entry ->
                    dimensionAliases.set(entry.getKey(), copyStrings(mapper, entry.getValue())));
        }
        if (metricAliases.isEmpty() && metrics != null) {
            for (JsonNode metric : metrics) {
                ArrayNode values = metricAliases.putArray(metric.path("id").asText());
                Set<String> seen = new LinkedHashSet<>();
                String title = metric.path("title").asText("");
                if (!title.isBlank()) {
                    seen.add(title);
                }
                for (JsonNode alias : metric.path("aliases")) {
                    if (!alias.asText("").isBlank()) {
                        seen.add(alias.asText());
                    }
                }
                seen.forEach(values::add);
            }
        }
        if (dimensionAliases.isEmpty()) {
            defaultDimensionAliases().forEach((key, values) -> {
                ArrayNode node = dimensionAliases.putArray(key);
                values.forEach(node::add);
            });
        }

        ArrayNode time = glossary.putArray("time");
        if (raw != null && raw.path("time").isArray() && raw.path("time").size() > 0) {
            for (JsonNode item : raw.path("time")) {
                time.add(timeNode(mapper, item));
            }
        } else {
            defaultTime().forEach(time::add);
        }
        return glossary;
    }

    static ObjectNode defaultMetadata(ObjectMapper mapper, List<JsonNode> metrics) {
        ObjectNode metadata = mapper.createObjectNode();
        metadata.put("defaultTenant", "100008");
        metadata.put("defaultDatasourceId", 2);
        ObjectNode range = metadata.putObject("defaultDateRange");
        range.put("start", "2026-10-01");
        range.put("end", "2026-12-09");
        ArrayNode pii = metadata.putArray("piiColumns");
        pii.add("planner_employee_ad");
        pii.add("planner_name");
        pii.add("planner_code");
        ArrayNode tables = metadata.putArray("tables");
        Map<String, ObjectNode> byTable = new LinkedHashMap<>();
        if (metrics != null) {
            for (JsonNode metric : metrics) {
                String schema = metric.path("schema").asText("");
                String name = metric.path("table").asText("");
                if (schema.isBlank() || name.isBlank()) {
                    continue;
                }
                String key = schema + "." + name;
                byTable.computeIfAbsent(key, ignored -> tableNode(mapper, schema, name, metric.path("periodKind").asText("")));
            }
        }
        byTable.values().forEach(tables::add);
        metadata.putArray("blockedTables");
        return metadata;
    }

    static ObjectNode normalizeMetadata(ObjectMapper mapper, JsonNode raw, List<JsonNode> metrics) {
        ObjectNode fallback = defaultMetadata(mapper, metrics);
        if (raw == null || !raw.isObject() || raw.isEmpty()) {
            return fallback;
        }
        ObjectNode metadata = fallback.deepCopy();
        if (raw.hasNonNull("defaultTenant")) {
            metadata.put("defaultTenant", raw.path("defaultTenant").asText("100008"));
        }
        if (raw.has("defaultDatasourceId")) {
            metadata.put("defaultDatasourceId", raw.path("defaultDatasourceId").asLong(2));
        }
        if (raw.path("defaultDateRange").isObject()) {
            metadata.set("defaultDateRange", raw.path("defaultDateRange").deepCopy());
        }
        if (raw.path("piiColumns").isArray()) {
            metadata.set("piiColumns", copyStrings(mapper, raw.path("piiColumns")));
        }
        if (raw.path("blockedTables").isArray()) {
            metadata.set("blockedTables", copyBlockedTables(mapper, raw.path("blockedTables")));
        }
        if (raw.path("tables").isArray() && raw.path("tables").size() > 0) {
            ArrayNode tables = mapper.createArrayNode();
            for (JsonNode item : raw.path("tables")) {
                tables.add(tableNode(mapper,
                        item.path("schema").asText(""),
                        item.path("name").asText(item.path("table").asText("")),
                        item.path("periodKind").asText(""),
                        item));
            }
            metadata.set("tables", tables);
        }
        return metadata;
    }

    static List<Map<String, Object>> validateGlossary(JsonNode glossary, List<Map<String, Object>> metrics) {
        List<Map<String, Object>> checks = new ArrayList<>();
        Set<String> metricIds = new LinkedHashSet<>();
        for (Map<String, Object> metric : metrics) {
            metricIds.add(String.valueOf(metric.get("id")));
        }
        boolean termsOk = glossary.path("terms").isArray() && glossary.path("terms").size() > 0;
        checks.add(check("terms", termsOk, "至少需要 1 条术语"));
        int termCount = glossary.path("terms").isArray() ? glossary.path("terms").size() : 0;
        int boundTermCount = 0;
        boolean termBindingsOk = true;
        String termBindingMessage = "";
        for (JsonNode term : glossary.path("terms")) {
            String metricId = term.path("metricId").asText("").trim();
            if (!metricId.isBlank()) {
                boundTermCount++;
                if (!metricIds.contains(metricId)) {
                    termBindingsOk = false;
                    termBindingMessage = "术语「" + term.path("term").asText("") + "」绑定到不存在的指标：" + metricId;
                    break;
                }
            }
        }
        if (termBindingsOk) {
            termBindingMessage = "已绑定 " + boundTermCount + " / " + termCount + " 条术语";
            if (boundTermCount == 0 && termCount > 0) {
                termBindingMessage += "；未绑定术语不会参与指标匹配";
            }
        }
        checks.add(check("termMetricBindings", termBindingsOk, termBindingMessage));

        Map<String, String> phraseOwner = new LinkedHashMap<>();
        boolean aliasOk = true;
        String aliasMessage = "别名都能落到已有指标";
        JsonNode metricAliases = glossary.path("aliases").path("metrics");
        if (metricAliases.isObject()) {
            var fields = metricAliases.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                if (!metricIds.contains(entry.getKey())) {
                    aliasOk = false;
                    aliasMessage = "别名指向了不存在的指标：" + entry.getKey();
                    break;
                }
                for (JsonNode phrase : entry.getValue()) {
                    String key = phrase.asText("").trim().toLowerCase(Locale.ROOT);
                    if (key.isBlank()) {
                        continue;
                    }
                    String owner = phraseOwner.putIfAbsent(key, entry.getKey());
                    if (owner != null && !owner.equals(entry.getKey())) {
                        aliasOk = false;
                        aliasMessage = "说法「" + phrase.asText() + "」同时指向 " + owner + " 和 " + entry.getKey();
                        break;
                    }
                }
                if (!aliasOk) {
                    break;
                }
            }
        }
        checks.add(check("aliases", aliasOk, aliasMessage));

        boolean timeOk = glossary.path("time").isArray() && glossary.path("time").size() > 0;
        String timeMessage = "时间说法完整";
        if (timeOk) {
            for (JsonNode item : glossary.path("time")) {
                if (item.path("id").asText("").isBlank() || !item.path("phrases").isArray() || item.path("phrases").isEmpty()) {
                    timeOk = false;
                    timeMessage = "每条时间说法都需要 ID 和短语";
                    break;
                }
            }
        } else {
            timeMessage = "至少需要 1 条时间说法";
        }
        checks.add(check("time", timeOk, timeMessage));
        return checks;
    }

    static List<Map<String, Object>> validateMetadata(JsonNode metadata) {
        List<Map<String, Object>> checks = new ArrayList<>();
        checks.add(check("tenant", !metadata.path("defaultTenant").asText("").isBlank(), "默认租户不能为空"));
        checks.add(check("datasource", metadata.path("defaultDatasourceId").asLong(0) > 0, "默认数据源必须有效"));
        boolean tablesOk = metadata.path("tables").isArray() && metadata.path("tables").size() > 0;
        String tableMessage = "表清单完整";
        if (tablesOk) {
            for (JsonNode table : metadata.path("tables")) {
                if (table.path("schema").asText("").isBlank() || table.path("name").asText("").isBlank()) {
                    tablesOk = false;
                    tableMessage = "每张表都需要 schema 和表名";
                    break;
                }
            }
        } else {
            tableMessage = "至少需要 1 张来源表";
        }
        checks.add(check("tables", tablesOk, tableMessage));
        return checks;
    }

    static ArrayNode termsArray(ObjectMapper mapper, JsonNode glossary) {
        if (glossary != null && glossary.isArray()) {
            return (ArrayNode) glossary;
        }
        ArrayNode terms = mapper.createArrayNode();
        if (glossary != null) {
            glossary.path("terms").forEach(terms::add);
        }
        return terms;
    }

    private static ObjectNode termNode(ObjectMapper mapper, JsonNode item) {
        ObjectNode term = mapper.createObjectNode();
        term.put("term", item.path("term").asText(""));
        term.put("definition", item.path("definition").asText(""));
        if (item.hasNonNull("metricId")) {
            term.put("metricId", item.path("metricId").asText());
        }
        if (item.path("metricIds").isArray()) {
            term.set("metricIds", copyStrings(mapper, item.path("metricIds")));
        }
        return term;
    }

    private static ObjectNode timeNode(ObjectMapper mapper, JsonNode item) {
        ObjectNode time = mapper.createObjectNode();
        time.put("id", item.path("id").asText(""));
        time.set("phrases", copyStrings(mapper, item.path("phrases")));
        time.put("resolve", item.path("resolve").asText(""));
        if (item.hasNonNull("pattern")) {
            time.put("pattern", item.path("pattern").asText());
        }
        return time;
    }

    private static ObjectNode tableNode(ObjectMapper mapper, String schema, String name, String periodKind) {
        return tableNode(mapper, schema, name, periodKind, mapper.missingNode());
    }

    private static ObjectNode tableNode(ObjectMapper mapper, String schema, String name, String periodKind, JsonNode raw) {
        ObjectNode table = mapper.createObjectNode();
        table.put("schema", schema);
        table.put("name", name);
        table.put("tenantColumn", raw.path("tenantColumn").asText("tenant_id"));
        String defaultPeriod = switch (periodKind) {
            case "snapshot" -> "period_code";
            case "planning" -> name.contains("jit_dun_demand") ? "jit_period_code" : "planning_period_code";
            case "date-range" -> name.contains("jit_dun_demand") ? "jit_period_code" : "";
            default -> "";
        };
        table.put("periodColumn", raw.path("periodColumn").asText(defaultPeriod));
        table.put("snapshotColumn", raw.path("snapshotColumn").asText("snapshot".equals(periodKind) ? "period_code" : ""));
        table.put("periodKind", raw.path("periodKind").asText(periodKind));
        table.set("sensitiveColumns", raw.path("sensitiveColumns").isArray()
                ? copyStrings(mapper, raw.path("sensitiveColumns"))
                : mapper.createArrayNode());
        return table;
    }

    private static ArrayNode copyBlockedTables(ObjectMapper mapper, JsonNode node) {
        ArrayNode values = mapper.createArrayNode();
        Set<String> seen = new LinkedHashSet<>();
        if (node != null && node.isArray()) {
            for (JsonNode item : node) {
                String schema = item.path("schema").asText("").trim();
                String name = item.path("name").asText(item.path("table").asText("")).trim();
                if (schema.isBlank() || name.isBlank()) {
                    continue;
                }
                long datasourceId = item.path("datasourceId").asLong(0);
                String key = datasourceId + "." + schema + "." + name;
                if (!seen.add(key)) {
                    continue;
                }
                ObjectNode blocked = mapper.createObjectNode();
                if (datasourceId > 0) {
                    blocked.put("datasourceId", datasourceId);
                }
                blocked.put("schema", schema);
                blocked.put("name", name);
                values.add(blocked);
            }
        }
        return values;
    }

    private static ArrayNode copyStrings(ObjectMapper mapper, JsonNode node) {
        ArrayNode values = mapper.createArrayNode();
        if (node != null && node.isArray()) {
            node.forEach(item -> {
                if (!item.asText("").isBlank()) {
                    values.add(item.asText());
                }
            });
        }
        return values;
    }

    private static List<ObjectNode> defaultTerms() {
        return List.of(
                term("W1-W9", "周计划桶，与 M1-M6 月桶是两套口径，不能相加。"),
                term("准确率", "物料计划准确率 = 实际分桶数量 / MRP 计划分桶数量。"),
                term("直接释放", "未再调整即释放。PR 看释放单数占比；预测看料号全部分桶组织数量等于调整后数量；叫料看 equal_mrp_total 占比。"),
                term("本期", "该指标当前最新可用期次。准确率优先取同时具备实际与计划来源的最新期次。")
        );
    }

    private static ObjectNode term(String name, String definition) {
        ObjectNode node = new ObjectMapper().createObjectNode();
        node.put("term", name);
        node.put("definition", definition);
        return node;
    }

    private static Map<String, List<String>> defaultDimensionAliases() {
        Map<String, List<String>> aliases = new LinkedHashMap<>();
        aliases.put("organization_code", List.of("组织", "各组织"));
        aliases.put("material", List.of("物料", "料号"));
        aliases.put("material_category_lv1", List.of("一级品类", "品类"));
        aliases.put("planning_type", List.of("计划类型"));
        aliases.put("period", List.of("期次", "各期次", "趋势"));
        return aliases;
    }

    private static List<ObjectNode> defaultTime() {
        ObjectMapper mapper = new ObjectMapper();
        return List.of(
                time(mapper, "current_period", List.of("本期", "最新", "当前"), "latest_complete_period", null),
                time(mapper, "current_month", List.of("本月"), "current_calendar_month", null),
                time(mapper, "last_month", List.of("上月", "上个月"), "previous_calendar_month", null),
                time(mapper, "named_period", List.of("指定期次"), "explicit_period", "(?i)[pwm]-?\\d{8}"),
                time(mapper, "named_month", List.of("10月", "11月", "12月"), "explicit_month", "(10|11|12)月")
        );
    }

    private static ObjectNode time(ObjectMapper mapper, String id, List<String> phrases, String resolve, String pattern) {
        ObjectNode node = mapper.createObjectNode();
        node.put("id", id);
        ArrayNode values = node.putArray("phrases");
        phrases.forEach(values::add);
        node.put("resolve", resolve);
        if (pattern != null) {
            node.put("pattern", pattern);
        }
        return node;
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
}
