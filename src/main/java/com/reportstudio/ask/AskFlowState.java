package com.reportstudio.ask;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 单次 Java 问数 turn 的唯一状态机。
 *
 * <p>LLM 只能通过工具调用推进状态；第一个终态产生后，后续工具调用一律不再被采纳。
 * 这样认证结果、SQL 预览和 respond 结论不会互相覆盖，也不再依赖 LLM 自报的终态。</p>
 */
public final class AskFlowState {
    public enum Terminal {
        CERTIFIED,
        REPORT_QUERY,
        EXPLORATORY,
        CLARIFICATION,
        CAPABILITY,
        NOT_FOUND,
        GENERAL
    }

    private static final Set<String> RESPONSE_KINDS =
            Set.of("clarification", "capability", "not_found", "general");
    private static final String DEFAULT_UNRESOLVED_CONCLUSION =
            "当前知识未覆盖这个问题。请补充报表、指标、时间范围或业务对象；不会再用全库探索 SQL 兜底。";
    private static final String FATAL_CONCLUSION = "问数规划暂不可用，请稍后重试。";

    private final String semanticVersion;
    private final String tenantId;
    private final long datasourceId;
    private final String selectedMetricId;
    private final Map<String, Object> selectedTable;
    private final String runtime;

    private Terminal terminal;
    private Map<String, Object> certified;
    private Map<String, Object> reportQuery;
    private Map<String, Object> workbenchQuery;
    private Map<String, Object> lastUnmatchedCertified;
    private final List<Map<String, Object>> sqlRuns = new ArrayList<>();
    private Map<String, Object> primarySql;
    private Map<String, Object> lastCompile;
    private String responseKind;
    private String responseConclusion;
    private List<String> missingFields = List.of();
    private Map<String, Object> catalog;
    private final List<Map<String, Object>> candidates = new ArrayList<>();
    private final List<Map<String, Object>> toolErrors = new ArrayList<>();
    private final Set<String> skills = new LinkedHashSet<>();
    private final Map<String, Map<String, Object>> knowledgeSources = new LinkedHashMap<>();
    private String lastAssistantText = "";
    private boolean fatal;

    public AskFlowState(String semanticVersion,
                        String tenantId,
                        long datasourceId,
                        String selectedMetricId,
                        Map<String, Object> selectedTable,
                        String runtime) {
        this.semanticVersion = semanticVersion == null ? "" : semanticVersion.trim();
        this.tenantId = tenantId == null ? "" : tenantId.trim();
        this.datasourceId = datasourceId;
        this.selectedMetricId = selectedMetricId == null || selectedMetricId.isBlank()
                ? null : selectedMetricId.trim();
        this.selectedTable = selectedTable == null ? null : new LinkedHashMap<>(selectedTable);
        this.runtime = runtime == null ? "java-agent" : runtime;
    }

    public boolean isTerminal() {
        return terminal != null;
    }

    public Terminal terminal() {
        return terminal;
    }

    public String semanticVersion() {
        return semanticVersion;
    }

    public String tenantId() {
        return tenantId;
    }

    public long datasourceId() {
        return datasourceId;
    }

    public String selectedMetricId() {
        return selectedMetricId;
    }

    public Map<String, Object> selectedTable() {
        return selectedTable;
    }

    public String runtime() {
        return runtime;
    }

    public Map<String, Object> certified() {
        return certified;
    }

    public Map<String, Object> primarySql() {
        return primarySql;
    }

    public List<Map<String, Object>> sqlRuns() {
        return List.copyOf(sqlRuns);
    }

    public List<Map<String, Object>> candidates() {
        return List.copyOf(candidates);
    }

    public List<Map<String, Object>> toolErrors() {
        return List.copyOf(toolErrors);
    }

    public List<String> skills() {
        return List.copyOf(skills);
    }

    public void recordSkill(String name) {
        if (name != null && !name.isBlank()) {
            skills.add(name.trim());
        }
    }

    public void recordKnowledgeSearch(Map<String, Object> result) {
        if (result == null || !(result.get("hits") instanceof List<?> hits)) {
            return;
        }
        int count = 0;
        for (Object item : hits) {
            if (count >= 3) {
                break;
            }
            if (item instanceof Map<?, ?> hit) {
                recordKnowledgeSource(hit, false);
                count++;
            }
        }
    }

    public void recordKnowledgeRead(Map<String, Object> result) {
        if (result != null) {
            recordKnowledgeSource(result, true);
        }
    }

    private void recordKnowledgeSource(Map<?, ?> source, boolean read) {
        String id = source.get("id") == null ? "" : String.valueOf(source.get("id"));
        if (id.isBlank()) {
            return;
        }
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", id);
        item.put("title", source.get("title") == null ? "" : String.valueOf(source.get("title")));
        item.put("section", source.get("section") == null ? "" : String.valueOf(source.get("section")));
        item.put("scope", source.get("scope") == null ? "" : String.valueOf(source.get("scope")));
        item.put("source", source.get("source") == null ? "" : String.valueOf(source.get("source")));
        item.put("path", source.get("path") == null ? "" : String.valueOf(source.get("path")));
        item.put("read", read);
        knowledgeSources.merge(id, item, (oldItem, newItem) -> {
            if (Boolean.TRUE.equals(oldItem.get("read")) && !Boolean.TRUE.equals(newItem.get("read"))) {
                return oldItem;
            }
            return newItem;
        });
    }

    public Map<String, Object> catalog() {
        return catalog;
    }

    public void recordCatalog(Map<String, Object> catalog) {
        if (catalog != null) {
            this.catalog = catalog;
        }
    }

    public void recordCompile(Map<String, Object> compiled) {
        if (compiled != null) {
            this.lastCompile = new LinkedHashMap<>(compiled);
        }
    }

    public Map<String, Object> lastCompile() {
        return lastCompile;
    }

    /**
     * 认证查询仅在 matched=true 时进入终态；未命中只作为可继续规划的信号。
     * 已经命中后再来的未命中/其他认证结果不会被采纳。
     */
    public boolean recordCertified(Map<String, Object> result) {
        if (result == null || isTerminal()) {
            return false;
        }
        Map<String, Object> copy = new LinkedHashMap<>(result);
        if (!Boolean.TRUE.equals(copy.get("matched"))) {
            this.lastUnmatchedCertified = copy;
            return false;
        }
        this.certified = copy;
        this.terminal = Terminal.CERTIFIED;
        return true;
    }

    /**
     * 保存按已收录报表知识生成并执行的只读查询结果。查询成功即为数据类终态，
     * 不再要求用户确认探索 SQL，也不允许模型再改写主结果。
     */
    public boolean recordReportQuery(Map<String, Object> result) {
        if (result == null || isTerminal()) {
            return false;
        }
        this.reportQuery = new LinkedHashMap<>(result);
        this.terminal = Terminal.REPORT_QUERY;
        return true;
    }

    /**
     * 记录一次成功的 APS 工作台查询结果。工作台查询不立即结束本轮：模型可以先查批次、
     * 再查汇总或明细，最后用 respond 总结；展示时采用本轮最近一次工作台查询结果。
     */
    public boolean recordWorkbenchQuery(Map<String, Object> result) {
        if (result == null || result.get("error") != null) {
            return false;
        }
        this.workbenchQuery = new LinkedHashMap<>(result);
        return true;
    }

    public Map<String, Object> lastUnmatchedCertified() {
        return lastUnmatchedCertified;
    }

    /**
     * 只记录服务端真实返回的预览结果。final=true 才可成为主查询并结束规划。
     */
    public boolean recordSqlPreview(Map<String, Object> preview, boolean finalQuery) {
        if (preview == null || isTerminal()) {
            return false;
        }
        Map<String, Object> copy = new LinkedHashMap<>(preview);
        copy.put("final", finalQuery);
        sqlRuns.add(copy);
        if (!finalQuery) {
            return false;
        }
        this.primarySql = copy;
        this.terminal = Terminal.EXPLORATORY;
        return true;
    }

    public boolean recordResponse(String kind, String conclusion, List<String> missing) {
        String normalized = kind == null ? "" : kind.trim().toLowerCase(Locale.ROOT);
        if (!RESPONSE_KINDS.contains(normalized)) {
            throw new IllegalArgumentException(
                    "kind 只能是 clarification, capability, not_found, general");
        }
        if (conclusion == null || conclusion.trim().isEmpty()) {
            throw new IllegalArgumentException("conclusion 不能为空");
        }
        if (isTerminal()) {
            return false;
        }
        this.responseKind = normalized;
        this.responseConclusion = conclusion.trim();
        this.missingFields = missing == null ? List.of() : List.copyOf(missing);
        this.terminal = switch (normalized) {
            case "clarification" -> Terminal.CLARIFICATION;
            case "capability" -> Terminal.CAPABILITY;
            case "not_found" -> Terminal.NOT_FOUND;
            default -> Terminal.GENERAL;
        };
        return true;
    }

    public void recordAssistantText(String text) {
        if (text != null && !text.isBlank()) {
            this.lastAssistantText = text.trim();
        }
    }

    public String lastAssistantText() {
        return lastAssistantText;
    }

    public void recordToolError(String tool, String code, String message, boolean retryable) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("tool", tool == null ? "" : tool);
        error.put("code", code == null || code.isBlank() ? "TOOL_FAILED" : code);
        error.put("message", message == null ? "" : message);
        error.put("retryable", retryable);
        toolErrors.add(error);
    }

    /**
     * 模型调用/循环本身失败（如超时、最终步数耗尽），不是一次普通工具错误。
     */
    public void recordFatal(String code, String message) {
        this.fatal = true;
        recordToolError("agent", code, message, true);
    }

    public boolean fatal() {
        return fatal;
    }

    public void mergeCandidates(List<Map<String, Object>> incoming) {
        if (incoming == null || incoming.isEmpty()) {
            return;
        }
        Set<String> seen = new LinkedHashSet<>();
        for (Map<String, Object> item : candidates) {
            seen.add(candidateKey(item));
        }
        for (Map<String, Object> item : incoming) {
            if (item == null) {
                continue;
            }
            String key = candidateKey(item);
            if (seen.add(key)) {
                candidates.add(new LinkedHashMap<>(item));
            }
        }
        candidates.sort((left, right) -> Integer.compare(scoreOf(right), scoreOf(left)));
        if (candidates.size() > 8) {
            candidates.subList(8, candidates.size()).clear();
        }
    }

    private static int scoreOf(Map<String, Object> candidate) {
        Object score = candidate.get("score");
        return score instanceof Number number ? number.intValue() : 0;
    }

    private static String candidateKey(Map<String, Object> candidate) {
        String schema = firstText(candidate, "schema", "schemaName");
        String table = firstText(candidate, "name", "table", "tableName");
        if (!schema.isEmpty() || !table.isEmpty()) {
            return schema + "." + table;
        }
        List<String> parts = new ArrayList<>();
        for (String key : new java.util.TreeSet<>(candidate.keySet())) {
            parts.add(key + "=" + candidate.get(key));
        }
        return String.join("|", parts);
    }

    private static String firstText(Map<String, Object> map, String... keys) {
        for (String key : keys) {
            Object value = map.get(key);
            if (value != null && !String.valueOf(value).isBlank()) {
                return String.valueOf(value);
            }
        }
        return "";
    }

    /**
     * 把状态机的唯一终态转换为现有 /api/ask 的扁平回答契约。
     */
    public Map<String, Object> buildAnswer(String question, String conversationId) {
        Map<String, Object> answer;
        if (terminal == null) {
            answer = workbenchQuery == null
                    ? buildUnresolved(question, conversationId)
                    : buildWorkbenchQuery(question, conversationId);
        } else {
            answer = switch (terminal) {
                case CERTIFIED -> buildCertified(question, conversationId);
                case REPORT_QUERY -> buildReportQuery(question, conversationId);
                case EXPLORATORY -> buildExploratory(question, conversationId);
                case CLARIFICATION, CAPABILITY, NOT_FOUND, GENERAL -> buildResponse(question, conversationId);
            };
            if (workbenchQuery != null && terminal == Terminal.GENERAL) {
                Map<String, Object> workbenchAnswer = buildWorkbenchQuery(question, conversationId);
                if (responseConclusion != null && !responseConclusion.isBlank()) {
                    workbenchAnswer.put("conclusion", responseConclusion);
                }
                answer = workbenchAnswer;
            }
        }
        if (!skills.isEmpty()) {
            answer.put("skills", List.copyOf(skills));
        }
        List<Map<String, Object>> sources = knowledgeSources();
        if (!sources.isEmpty()) {
            answer.put("knowledgeSources", sources);
        }
        return answer;
    }

    private List<Map<String, Object>> knowledgeSources() {
        List<Map<String, Object>> read = new ArrayList<>();
        List<Map<String, Object>> searched = new ArrayList<>();
        for (Map<String, Object> source : knowledgeSources.values()) {
            boolean wasRead = Boolean.TRUE.equals(source.get("read"));
            Map<String, Object> publicView = new LinkedHashMap<>(source);
            publicView.remove("read");
            if (wasRead) {
                read.add(publicView);
            } else {
                searched.add(publicView);
            }
        }
        if (!read.isEmpty()) {
            return read.size() > 8 ? new ArrayList<>(read.subList(0, 8)) : read;
        }
        return searched.size() > 3 ? new ArrayList<>(searched.subList(0, 3)) : searched;
    }

    private Map<String, Object> buildCertified(String question, String conversationId) {
        Map<String, Object> answer = certified == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(certified);
        putIdentity(answer, question, conversationId);
        answer.put("kind", AnswerKind.CERTIFIED.value());
        answer.put("runtime", runtime);
        answer.put("agent", answer.getOrDefault("agent", "report-studio-java-agent"));
        answer.put("semanticVersion", semanticVersion);
        answer.put("matched", true);
        answer.put("certified", Boolean.TRUE.equals(answer.get("certified")) || !answer.containsKey("certified"));
        return withToolErrors(answer);
    }

    private Map<String, Object> buildExploratory(String question, String conversationId) {
        Map<String, Object> answer = primarySql == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(primarySql);
        putIdentity(answer, question, conversationId);
        answer.put("kind", AnswerKind.EXPLORATORY.value());
        answer.put("runtime", runtime);
        answer.put("agent", answer.getOrDefault("agent", "report-studio-java-agent"));
        answer.put("semanticVersion", semanticVersion);
        answer.put("matched", true);
        answer.put("certified", false);
        answer.put("needsSqlConfirm", true);
        answer.put("rows", List.of());
        answer.put("columns", List.of());
        answer.put("rowCount", 0);
        if (answer.get("conclusion") == null || String.valueOf(answer.get("conclusion")).isBlank()) {
            answer.put("conclusion", "已生成探索性只读 SQL，确认后才会执行查询。");
        }
        return withToolErrors(answer);
    }

    private Map<String, Object> buildReportQuery(String question, String conversationId) {
        Map<String, Object> answer = reportQuery == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(reportQuery);
        putIdentity(answer, question, conversationId);
        answer.put("kind", AnswerKind.REPORT_QUERY.value());
        answer.put("runtime", runtime);
        answer.put("agent", answer.getOrDefault("agent", "report-studio-java-agent"));
        answer.put("semanticVersion", semanticVersion);
        answer.put("matched", true);
        answer.put("certified", false);
        answer.put("needsSqlConfirm", false);
        if (answer.get("conclusion") == null || String.valueOf(answer.get("conclusion")).isBlank()) {
            Object count = answer.getOrDefault("rowCount", 0);
            answer.put("conclusion", "已按已收录的运营报表知识执行只读查询，返回 " + count + " 行。");
        }
        return withToolErrors(answer);
    }

    private Map<String, Object> buildWorkbenchQuery(String question, String conversationId) {
        Map<String, Object> answer = workbenchQuery == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(workbenchQuery);
        putIdentity(answer, question, conversationId);
        answer.put("kind", AnswerKind.WORKBENCH_QUERY.value());
        answer.put("runtime", runtime);
        answer.put("agent", answer.getOrDefault("agent", "report-studio-java-agent"));
        answer.put("semanticVersion", semanticVersion);
        answer.put("matched", true);
        answer.put("certified", false);
        answer.put("needsSqlConfirm", false);
        String finalText = lastAssistantText == null ? "" : lastAssistantText.trim();
        if (!finalText.isBlank()) {
            // 模型在工作台查询后直接用文本结束时，把它的总结作为结论，而不是丢回默认话术。
            answer.put("conclusion", finalText);
        } else if (answer.get("conclusion") == null || String.valueOf(answer.get("conclusion")).isBlank()) {
            Object count = answer.getOrDefault("rowCount", 0);
            answer.put("conclusion", "已查询 APS 工作台数据，返回 " + count + " 行。");
        }
        return withToolErrors(answer);
    }

    private Map<String, Object> buildResponse(String question, String conversationId) {
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("queryId", "");
        answer.put("question", question);
        answer.put("matched", false);
        answer.put("certified", false);
        answer.put("llmEnabled", true);
        answer.put("runtime", runtime);
        answer.put("semanticVersion", semanticVersion);
        answer.put("conclusion", responseConclusion);
        answer.put("kind", responseKind);
        if ("clarification".equals(responseKind)) {
            answer.put("needsClarification", true);
            answer.put("missingFields", new ArrayList<>(missingFields));
            answer.put("candidates", new ArrayList<>(candidates));
        } else if ("capability".equals(responseKind)) {
            addCatalogSummary(answer);
        } else if ("not_found".equals(responseKind)) {
            answer.put("needsExploration", true);
            answer.put("explorationAvailable", true);
            answer.put("candidates", new ArrayList<>(candidates));
            addCatalogSummary(answer);
        } else {
            addCatalogSummary(answer);
        }
        putIdentity(answer, question, conversationId);
        return withToolErrors(answer);
    }

    private Map<String, Object> buildUnresolved(String question, String conversationId) {
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("queryId", "");
        answer.put("question", question);
        answer.put("matched", false);
        answer.put("needsExploration", true);
        answer.put("explorationAvailable", true);
        answer.put("certified", false);
        answer.put("llmEnabled", true);
        answer.put("runtime", runtime);
        answer.put("semanticVersion", semanticVersion);
        answer.put("conclusion", fatal ? FATAL_CONCLUSION : DEFAULT_UNRESOLVED_CONCLUSION);
        answer.put("kind", AnswerKind.UNRESOLVED.value());
        answer.put("candidates", new ArrayList<>(candidates));
        addCatalogSummary(answer);
        putIdentity(answer, question, conversationId);
        return withToolErrors(answer);
    }

    private void addCatalogSummary(Map<String, Object> answer) {
        List<Map<String, Object>> suggestions = new ArrayList<>();
        List<String> sampleQuestions = new ArrayList<>();
        Object rawMetrics = catalog == null ? null : catalog.get("metrics");
        if (rawMetrics instanceof List<?> metrics) {
            for (Object item : metrics) {
                if (!(item instanceof Map<?, ?> metric)) {
                    continue;
                }
                Map<String, Object> suggestion = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : metric.entrySet()) {
                    suggestion.put(String.valueOf(entry.getKey()), entry.getValue());
                }
                suggestions.add(suggestion);
                Object samples = metric.get("sampleQuestions");
                if (samples instanceof List<?> list) {
                    for (Object sample : list) {
                        if (sample instanceof String text && !text.isBlank()) {
                            sampleQuestions.add(text);
                        }
                    }
                }
                if (suggestions.size() >= 6 && sampleQuestions.size() >= 8) {
                    break;
                }
            }
        }
        answer.put("suggestions", suggestions.size() > 6 ? suggestions.subList(0, 6) : suggestions);
        answer.put("sampleQuestions",
                sampleQuestions.size() > 8 ? sampleQuestions.subList(0, 8) : sampleQuestions);
    }

    private void putIdentity(Map<String, Object> answer, String question, String conversationId) {
        answer.putIfAbsent("question", question);
        if (conversationId != null && !conversationId.isBlank()) {
            answer.putIfAbsent("conversationId", conversationId);
        }
        if (!tenantId.isBlank()) {
            answer.putIfAbsent("tenantId", tenantId);
        }
        if (selectedTable != null) {
            answer.putIfAbsent("selectedTable", selectedTable);
        }
        if (answer.get("semanticVersion") == null || String.valueOf(answer.get("semanticVersion")).isBlank()) {
            answer.put("semanticVersion", semanticVersion);
        }
    }

    public static Map<String, Object> toolError(String code, String message, boolean retryable) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", message == null ? "" : message);
        error.put("retryable", retryable);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("error", error);
        return out;
    }

    private Map<String, Object> withToolErrors(Map<String, Object> answer) {
        if (!toolErrors.isEmpty()) {
            answer.put("toolErrors", new ArrayList<>(toolErrors));
        }
        return answer;
    }
}
