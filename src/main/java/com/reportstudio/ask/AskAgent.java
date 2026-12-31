package com.reportstudio.ask;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.reportstudio.observability.AskMetrics;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.util.TablesNamesFinder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Java 问数引擎：一个有界的模型工具调用循环 + {@link AskFlowState} 唯一终态状态机。
 *
 * <p>所有工具直接调用进程内领域服务。已发布指标走认证查询；已收录的运营报表由模型依据
 * skill 参考知识生成只读 SQL，并通过受表范围约束的报表查询工具执行。口径、机制和实现类问题
 * 只走知识路径，不为了回答解释问题而做认证预检或执行数据查询。</p>
 */
@Service
public class AskAgent {
    private static final Logger LOG = LoggerFactory.getLogger(AskAgent.class);
    public static final String RUNTIME = "java-agent";
    public static final String AGENT_NAME = "report-studio-java-agent";
    private static final String SYSTEM_PROMPT = loadSystemPrompt();

    private final AskDataService askData;
    private final AskExploreService explore;
    private final SemanticAdminService semantic;
    private final AskLlmClient llm;
    private final AskMetrics metrics;
    private final ObjectMapper mapper;
    private final AskSkillRegistry skillRegistry;
    private final AskWikiService wiki;
    private final int maxSteps;
    private final long totalTimeoutMs;

    @Autowired
    public AskAgent(AskDataService askData,
                    AskExploreService explore,
                    SemanticAdminService semantic,
                    AskLlmClient llm,
                    AskMetrics metrics,
                    ObjectMapper mapper,
                    @Value("${report-studio.ask.agent-max-steps:8}") int maxSteps,
                    @Value("${report-studio.ask.agent-total-timeout-ms:120000}") long totalTimeoutMs,
                    AskSkillRegistry skillRegistry,
                    AskWikiService wiki) {
        this.askData = askData;
        this.explore = explore;
        this.semantic = semantic;
        this.llm = llm;
        this.metrics = metrics;
        this.mapper = mapper;
        this.skillRegistry = skillRegistry == null ? AskSkillRegistry.disabled() : skillRegistry;
        this.wiki = wiki == null ? new AskWikiService(List.of()) : wiki;
        this.maxSteps = Math.max(1, maxSteps);
        this.totalTimeoutMs = Math.max(1_000L, totalTimeoutMs);
    }

    public AskAgent(AskDataService askData,
                    AskExploreService explore,
                    SemanticAdminService semantic,
                    AskLlmClient llm,
                    AskMetrics metrics,
                    ObjectMapper mapper,
                    int maxSteps,
                    long totalTimeoutMs,
                    AskSkillRegistry skillRegistry) {
        this(askData, explore, semantic, llm, metrics, mapper, maxSteps, totalTimeoutMs,
                skillRegistry, new AskWikiService(List.of()));
    }

    public AskAgent(AskDataService askData,
                    AskExploreService explore,
                    SemanticAdminService semantic,
                    AskLlmClient llm,
                    AskMetrics metrics,
                    ObjectMapper mapper,
                    int maxSteps,
                    long totalTimeoutMs) {
        this(askData, explore, semantic, llm, metrics, mapper, maxSteps, totalTimeoutMs,
                AskSkillRegistry.disabled());
    }

    public boolean enabled() {
        return llm != null && llm.enabled();
    }

    public Map<String, Object> ask(AskConversationService.Prepared prepared,
                                   Consumer<Map<String, String>> stages) {
        if (!enabled()) {
            throw new IllegalStateException("Java 问数引擎未启用：LLM 未配置");
        }
        SemanticCatalog view = askData.lockedCatalog(prepared.semanticVersion());
        String version = view.version();
        String requestedVersion = prepared.semanticVersion();
        if (requestedVersion != null && !requestedVersion.isBlank()
                && !requestedVersion.trim().equals(version)) {
            throw new IllegalStateException("语义版本未锁定：" + requestedVersion);
        }
        String tenantId = AskQueryContext.tenant(view.defaultTenant());
        long datasourceId = AskQueryContext.datasource(view.defaultDatasourceId());
        AskFlowState state = new AskFlowState(
                version, tenantId, datasourceId,
                prepared.selectedMetricId(), prepared.selectedTable(), RUNTIME);
        Map<String, Object> catalog = semantic.publishedCatalogForAgent(version);
        requireScope(catalog, state, "get_published_catalog");
        state.recordCatalog(catalog);

        List<AskSkill> availableSkills = skillRegistry.skills();
        String skillText = (prepared.originalQuestion() == null ? "" : prepared.originalQuestion())
                + "\n" + (prepared.question() == null ? "" : prepared.question());
        List<AskSkill> activeSkills = availableSkills.isEmpty()
                ? List.of() : skillRegistry.matching(skillText);
        boolean explanation = isExplanationQuestion(skillText);
        if (explanation) {
            metrics.increment("ask.engine.java.preflight.explanation_skip");
            if (!activeSkills.isEmpty()) {
                metrics.increment("ask.engine.java.preflight.skill_skip");
            }
        } else {
            Map<String, Object> deterministic = tryPublishedMetricPreflight(prepared, view, state);
            if (deterministic != null) {
                metrics.add("ask.engine.java.steps", 0L);
                recordAnswerMetrics(state, deterministic);
                return deterministic;
            }
        }

        for (AskSkill skill : activeSkills) {
            state.recordSkill(skill.name());
            metrics.increment("ask.engine.java.skill.active." + skill.name());
        }
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(message("system", buildSystemPrompt(availableSkills, activeSkills)));
        messages.add(message("user", buildUserPrompt(prepared, activeSkills)));
        List<Map<String, Object>> toolDefs = AskToolSchema.tools(!availableSkills.isEmpty());
        long deadline = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(totalTimeoutMs);
        int steps = 0;
        if (stages != null) {
            stages.accept(stage("plan", "正在由 Java 问数引擎规划查询路径"));
        }
        try {
            while (steps < maxSteps && !state.isTerminal()) {
                if (System.nanoTime() >= deadline) {
                    state.recordFatal("AGENT_TIMEOUT", "问数规划超过总时间预算");
                    break;
                }
                AskLlmClient.ChatResult result = llm.chat(List.copyOf(messages), toolDefs);
                steps++;
                state.recordAssistantText(result.content());
                if (result.toolCalls() == null || result.toolCalls().isEmpty()) {
                    break;
                }
                Map<String, Object> assistant = result.assistantMessage() == null
                        ? new LinkedHashMap<>()
                        : new LinkedHashMap<>(result.assistantMessage());
                if (assistant.isEmpty()) {
                    assistant.put("role", "assistant");
                    assistant.put("content", result.content() == null ? "" : result.content());
                }
                messages.add(assistant);
                for (AskLlmClient.ToolCall call : result.toolCalls()) {
                    if (state.isTerminal()) {
                        break;
                    }
                    if (System.nanoTime() >= deadline) {
                        state.recordFatal("AGENT_TIMEOUT", "问数规划超过总时间预算");
                        break;
                    }
                    Map<String, Object> toolResult = invokeTool(call, state);
                    if (state.isTerminal()) {
                        break;
                    }
                    Map<String, Object> toolMessage = new LinkedHashMap<>();
                    toolMessage.put("role", "tool");
                    toolMessage.put("tool_call_id", call.id());
                    toolMessage.put("content", json(toolResult));
                    messages.add(toolMessage);
                }
            }
            if (!state.isTerminal() && steps >= maxSteps) {
                metrics.increment("ask.engine.java.max_steps");
                boolean recovered = false;
                if (System.nanoTime() < deadline) {
                    try {
                        recovered = forceFinalResponse(messages, !availableSkills.isEmpty(), state);
                    } catch (AskLlmClient.LlmCallException ex) {
                        LOG.warn("Java 问数引擎步数用尽后的收尾调用失败：status={}, message={}",
                                ex.status(), ex.getMessage());
                    }
                }
                if (!recovered) {
                    // 模型在元数据检索/澄清判断上来回试探但未给终态时，不要把半成品暴露为服务故障；
                    // 让用户确认口径比返回 unresolved 更接近真实问数场景。
                    state.recordResponse(
                            "clarification",
                            "已检索当前可用口径和元数据，但还不足以给出确定答案。"
                                    + "请补充或确认统计对象、时间范围、过滤条件和分组维度。",
                            List.of("统计对象", "时间范围", "过滤条件", "分组维度"));
                    metrics.increment("ask.engine.java.max_steps_clarify");
                    LOG.info("Java 问数引擎达到最大步数 {}，转为澄清终态", maxSteps);
                }
            }
        } catch (AskLlmClient.LlmCallException ex) {
            LOG.warn("Java 问数引擎模型调用失败：status={}, retryable={}, message={}",
                    ex.status(), ex.retryable(), ex.getMessage());
            throw new IllegalStateException("问数模型调用失败：" + ex.getMessage(), ex);
        } finally {
            metrics.add("ask.engine.java.steps", steps);
        }
        Map<String, Object> answer = state.buildAnswer(prepared.originalQuestion(), prepared.conversationId());
        recordAnswerMetrics(state, answer);
        return answer;
    }

    /**
     * 工具步数用尽时再给模型一次只能调用 respond 的机会，让它把已经检索到的内容整理成
     * 有依据的回答，而不是把“步数用尽”直接暴露成通用澄清话术。
     */
    private boolean forceFinalResponse(List<Map<String, Object>> messages, boolean skillsEnabled,
                                       AskFlowState state) {
        Map<String, Object> respondTool = AskToolSchema.tools(skillsEnabled).stream()
                .filter(tool -> "respond".equals(toolName(tool)))
                .findFirst()
                .orElse(null);
        if (respondTool == null) {
            return false;
        }
        List<Map<String, Object>> finalMessages = new ArrayList<>(messages);
        finalMessages.add(message("user",
                "本轮工具调用步数已用尽，不能再检索或查询。请只依据上面已经返回的知识片段和工具结果，"
                        + "立即调用 respond 工具给出当前能给出的最佳中文回答：先写已确认的内容和依据，"
                        + "再写仍未确认或无法取数的部分，以及用户下一步最少需要补充什么。"
                        + "若已有页面或对象的基础说明，直接说明它是什么、看哪些字段/口径、在哪里查看，不要只回复“证据不足”。"
                        + "不得编造未检索到的内容。"));
        AskLlmClient.ChatResult result = llm.chat(finalMessages, List.of(respondTool), "required");
        if (result == null || result.toolCalls() == null) {
            return false;
        }
        for (AskLlmClient.ToolCall call : result.toolCalls()) {
            if (!"respond".equals(call.name())) {
                continue;
            }
            invokeTool(call, state);
            if (state.isTerminal()) {
                metrics.increment("ask.engine.java.max_steps_recovered");
                return true;
            }
        }
        return false;
    }

    private static String toolName(Map<String, Object> tool) {
        if (tool == null || !(tool.get("function") instanceof Map<?, ?> function)) {
            return "";
        }
        Object name = function.get("name");
        return name == null ? "" : String.valueOf(name);
    }

    /**
     * 已发布指标确定性优先：先走既有 Java 编译器做规则匹配，命中后直接执行认证查询，
     * 不让模型在认证口径和探索 SQL 之间自由选择。规则未命中、无已发布口径或用户已选表时
     * 才进入模型工具循环。
     */
    private Map<String, Object> tryPublishedMetricPreflight(
            AskConversationService.Prepared prepared, SemanticCatalog view, AskFlowState state) {
        if (prepared.selectedTable() != null) {
            return null;
        }
        try {
            String metricId = prepared.selectedMetricId();
            if (metricId == null || metricId.isBlank()) {
                metricId = metricIdForExactSample(view, prepared.question());
            }
            Map<String, Object> compiled = askData.compilePublished(
                    prepared.question(), metricId, state.semanticVersion());
            if (compiled == null || !Boolean.TRUE.equals(compiled.get("matched"))) {
                return null;
            }
            Map<String, Object> result = askData.queryPublished(
                    prepared.question(), metricId, state.semanticVersion());
            requireScope(result, state, "run_certified_query");
            if (!state.recordCertified(result)) {
                return null;
            }
            metrics.increment("ask.engine.java.preflight.certified");
            return state.buildAnswer(prepared.originalQuestion(), prepared.conversationId());
        } catch (RuntimeException ex) {
            LOG.info("Java 发布指标确定性预匹配失败，继续模型规划：{}", safeMessage(ex));
            return null;
        }
    }

    /**
     * 已发布样例问题/指标标准问法 exact-match 后直接锁定该指标，避免用户问法本身命中标准样例时
     * 还要靠模型自由选择认证或探索路径。
     */
    private static String metricIdForExactSample(SemanticCatalog view, String question) {
        if (view == null || question == null || question.isBlank()) {
            return null;
        }
        String normalized = question.trim();
        List<SemanticCatalog.Metric> metrics = view.metrics();
        if (metrics == null) {
            return null;
        }
        for (SemanticCatalog.Metric metric : metrics) {
            if (metric.sampleQuestions() != null) {
                for (String sample : metric.sampleQuestions()) {
                    if (sample != null && normalized.equals(sample.trim())) {
                        return metric.id();
                    }
                }
            }
            if (metric.examples() != null) {
                for (SemanticCatalog.Example example : metric.examples()) {
                    if (example != null && example.question() != null
                            && normalized.equals(example.question().trim())) {
                        return metric.id();
                    }
                }
            }
        }
        return null;
    }

    private void recordAnswerMetrics(AskFlowState state, Map<String, Object> answer) {
        metrics.increment("ask.engine.java.answers");
        metrics.increment("ask.engine.java.kind." + String.valueOf(answer.get("kind")));
        if (!state.toolErrors().isEmpty()) {
            metrics.increment("ask.engine.java.tool_errors");
        }
    }

    private Map<String, Object> invokeTool(AskLlmClient.ToolCall call, AskFlowState state) {
        long started = System.nanoTime();
        String toolName = call.name() == null ? "" : call.name();
        try {
            JsonNode args = parseArguments(call.arguments());
            Map<String, Object> result = dispatch(toolName, args, state);
            metrics.increment("ask.engine.java.tool." + toolName);
            return result;
        } catch (ToolFailure ex) {
            LOG.info("Java 问数工具调用被拒绝：tool={}, code={}, message={}",
                    toolName, ex.code, ex.getMessage());
            state.recordToolError(toolName, ex.code, ex.getMessage(), ex.retryable);
            return AskFlowState.toolError(ex.code, ex.getMessage(), ex.retryable);
        } catch (IllegalArgumentException | NoSuchElementException ex) {
            String message = safeMessage(ex);
            LOG.info("Java 问数工具执行被拒绝：tool={}, message={}", toolName, message);
            state.recordToolError(toolName, "TOOL_REJECTED", message, false);
            return AskFlowState.toolError("TOOL_REJECTED", message, false);
        } catch (RuntimeException ex) {
            LOG.warn("Java 问数引擎工具执行异常：tool={}, durationMs={}",
                    toolName, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), ex);
            String message = toolName + " 调用失败";
            state.recordToolError(toolName, "TOOL_FAILED", message, true);
            return AskFlowState.toolError("TOOL_FAILED", message, true);
        }
    }

    private Map<String, Object> dispatch(String toolName, JsonNode args, AskFlowState state) {
        switch (toolName) {
            case "search_knowledge": {
                String query = requiredText(args, "query");
                String scope = optionalText(args, "scope");
                int limit = optionalInt(args, "limit", 6);
                Map<String, Object> result = wiki.search(query, scope, limit);
                state.recordKnowledgeSearch(result);
                metrics.increment("ask.engine.java.knowledge.search");
                return result;
            }
            case "read_knowledge": {
                String id = requiredText(args, "id");
                Map<String, Object> result;
                try {
                    result = wiki.read(id);
                } catch (IllegalArgumentException ex) {
                    throw new ToolFailure("KNOWLEDGE_ENTRY_NOT_FOUND", safeMessage(ex), false);
                }
                state.recordKnowledgeRead(result);
                metrics.increment("ask.engine.java.knowledge.read");
                return result;
            }
            case "get_published_catalog": {
                return state.catalog() == null ? Map.of("metrics", List.of()) : state.catalog();
            }
            case "get_published_metric": {
                String metricId = requiredText(args, "metric_id");
                Map<String, Object> result = semantic.publishedMetric(metricId, state.semanticVersion());
                requireScope(result, state, toolName);
                return result;
            }
            case "get_published_example": {
                String exampleId = requiredText(args, "example_id");
                Map<String, Object> result = semantic.publishedExample(exampleId, state.semanticVersion());
                requireScope(result, state, toolName);
                return result;
            }
            case "compile_metric_sql": {
                String question = requiredText(args, "question");
                String metricId = effectiveMetricId(state, optionalText(args, "metric_id"));
                Map<String, Object> result = askData.compilePublished(
                        question, metricId, state.semanticVersion());
                requireScope(result, state, toolName);
                state.recordCompile(result);
                return result;
            }
            case "run_certified_query": {
                String question = requiredText(args, "question");
                String metricId = effectiveMetricId(state, optionalText(args, "metric_id"));
                Map<String, Object> result = askData.queryPublished(
                        question, metricId, state.semanticVersion());
                requireScope(result, state, toolName);
                state.recordCertified(result);
                return result;
            }
            case "run_report_sql": {
                if (state.skills().isEmpty()) {
                    throw new ToolFailure("REPORT_KNOWLEDGE_REQUIRED",
                            "请先加载包含运营报表表结构和查询 SQL 的 aps-plan-ask，再生成并执行报表查询", false);
                }
                String sql = requiredText(args, "sql");
                Map<String, Object> result = explore.queryReport(sql, Map.of());
                requireScope(result, state, toolName);
                metrics.increment("ask.engine.java.report_query");
                if (!state.recordReportQuery(result)) {
                    throw new ToolFailure("QUERY_NOT_RECORDED", "报表查询结果未被采纳", false);
                }
                return result;
            }
            case "run_workbench_sql": {
                String sql = requiredText(args, "sql");
                Map<String, Object> result = explore.queryWorkbench(sql, Map.of());
                requireScope(result, state, toolName);
                metrics.increment("ask.engine.java.workbench_query");
                state.recordWorkbenchQuery(result);
                return result;
            }
            case "search_ask_tables": {
                String query = optionalText(args, "query");
                Map<String, Object> result = explore.search(query);
                requireScope(result, state, toolName);
                state.mergeCandidates(extractCandidates(result));
                return result;
            }
            case "describe_ask_table": {
                String schema = requiredText(args, "schema_name");
                String table = requiredText(args, "table");
                requireSelectedTable(state, schema, table);
                Map<String, Object> result = explore.table(schema, table);
                requireScope(result, state, toolName);
                return result;
            }
            case "run_readonly_sql": {
                String sql = requiredText(args, "sql");
                boolean finalQuery = optionalBoolean(args, "final");
                requireSelectedTableInSql(state, sql);
                Map<String, Object> result = explore.preview(sql);
                requireScope(result, state, toolName);
                state.recordSqlPreview(result, finalQuery);
                return result;
            }
            case "respond": {
                String kind = requiredText(args, "kind");
                String conclusion = requiredText(args, "conclusion");
                List<String> missing = stringList(args, "missing_fields");
                try {
                    state.recordResponse(kind, conclusion, missing);
                } catch (IllegalArgumentException ex) {
                    throw new ToolFailure("INVALID_RESPONSE_KIND", ex.getMessage(), false);
                }
                Map<String, Object> recorded = new LinkedHashMap<>();
                recorded.put("recorded", true);
                return recorded;
            }
            case "load_skill": {
                String name = requiredText(args, "name");
                AskSkill skill = findSkill(name);
                state.recordSkill(skill.name());
                metrics.increment("ask.engine.java.skill.load." + skill.name());
                return skillPayload(skill);
            }
            case "read_skill_reference": {
                String skillName = optionalText(args, "skill_name");
                AskSkill skill;
                if (skillName.isBlank()) {
                    List<AskSkill> all = skillRegistry.skills();
                    if (all.size() != 1) {
                        throw new ToolFailure("SKILL_NAME_REQUIRED",
                                "存在多个或没有可用 skill，请指定 skill_name", false);
                    }
                    skill = all.get(0);
                } else {
                    skill = findSkill(skillName);
                }
                String path = requiredText(args, "path");
                AskSkillRegistry.Reference reference;
                try {
                    reference = skillRegistry.readReference(skill, path);
                } catch (IllegalArgumentException ex) {
                    throw new ToolFailure("SKILL_REFERENCE_NOT_FOUND", safeMessage(ex), false);
                }
                state.recordSkill(skill.name());
                metrics.increment("ask.engine.java.skill.reference." + skill.name());
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("skill", skill.name());
                result.put("path", reference.path());
                result.put("content", reference.content());
                result.put("references", skill.referencePaths());
                return result;
            }
            default:
                throw new ToolFailure("UNKNOWN_TOOL", "未知工具：" + toolName, false);
        }
    }

    private AskSkill findSkill(String name) {
        return skillRegistry.find(name)
                .orElseThrow(() -> new ToolFailure("UNKNOWN_SKILL",
                        "未找到可用 skill：" + name, false));
    }

    private static Map<String, Object> skillPayload(AskSkill skill) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("name", skill.name());
        result.put("description", skill.description());
        result.put("content", skill.body());
        result.put("references", skill.referencePaths());
        result.put("triggers", skill.triggers());
        return result;
    }

    private String effectiveMetricId(AskFlowState state, String requested) {
        String selected = state.selectedMetricId();
        if (selected != null) {
            if (requested != null && !requested.isBlank() && !selected.equals(requested.trim())) {
                throw new ToolFailure("SELECTED_METRIC_MISMATCH",
                        "用户已选定指标 " + selected + "，不能改查其他指标", false);
            }
            return selected;
        }
        return requested == null || requested.isBlank() ? null : requested.trim();
    }

    private void requireSelectedTable(AskFlowState state, String schema, String table) {
        Map<String, Object> selected = state.selectedTable();
        if (selected == null) {
            return;
        }
        String wantSchema = firstText(selected, "schema", "schemaName");
        String wantTable = firstText(selected, "name", "table", "tableName");
        if (wantTable.isBlank()) {
            return;
        }
        boolean schemaOk = wantSchema.isBlank()
                || wantSchema.equalsIgnoreCase(schema == null ? "" : schema.trim());
        boolean tableOk = wantTable.equalsIgnoreCase(table == null ? "" : table.trim());
        if (!schemaOk || !tableOk) {
            throw new ToolFailure("SELECTED_TABLE_MISMATCH",
                    "用户已选定表 " + wantSchema + "." + wantTable + "，不能改查其他表", false);
        }
    }

    private void requireSelectedTableInSql(AskFlowState state, String sql) {
        Map<String, Object> selected = state.selectedTable();
        if (selected == null) {
            return;
        }
        String wantSchema = firstText(selected, "schema", "schemaName")
                .toLowerCase(Locale.ROOT);
        String wantTable = firstText(selected, "name", "table", "tableName")
                .toLowerCase(Locale.ROOT);
        if (wantTable.isBlank()) {
            return;
        }
        List<String> tables;
        try {
            Statement statement = CCJSqlParserUtil.parse(sql);
            tables = new TablesNamesFinder().getTableList(statement);
        } catch (Exception ex) {
            throw new ToolFailure("SQL_UNPARSEABLE", "SQL 无法解析：" + safeMessage(ex), false);
        }
        for (String rawTable : tables) {
            String raw = rawTable == null ? "" : rawTable.replace("\"", "").replace("`", "").trim();
            int dot = raw.lastIndexOf('.');
            String schema = dot > 0 ? raw.substring(0, dot) : "";
            String table = dot > 0 ? raw.substring(dot + 1) : raw;
            boolean schemaOk = wantSchema.isBlank() || schema.isBlank()
                    || wantSchema.equalsIgnoreCase(schema);
            boolean tableOk = wantTable.equalsIgnoreCase(table);
            if (!schemaOk || !tableOk) {
                throw new ToolFailure("SELECTED_TABLE_MISMATCH",
                        "用户已选定表 " + wantSchema + "." + wantTable
                                + "，SQL 不能引用其他表：" + raw, false);
            }
        }
    }

    private void requireScope(Map<String, Object> result, AskFlowState state, String toolName) {
        if (result == null) {
            throw new ToolFailure("EMPTY_RESULT", toolName + " 返回为空", false);
        }
        Object version = result.get("semanticVersion");
        if (version != null && !String.valueOf(version).isBlank()
                && !state.semanticVersion().equals(String.valueOf(version))) {
            throw new ToolFailure("SCOPE_MISMATCH",
                    toolName + " 返回的 semanticVersion 与锁定版本不一致", false);
        }
        Object tenant = result.get("tenantId");
        if (tenant != null && !String.valueOf(tenant).isBlank()
                && !state.tenantId().isBlank()
                && !state.tenantId().equals(String.valueOf(tenant))) {
            throw new ToolFailure("SCOPE_MISMATCH",
                    toolName + " 返回的 tenantId 与锁定租户不一致", false);
        }
        Object datasource = result.get("datasourceId");
        if (datasource instanceof Number number && state.datasourceId() > 0
                && number.longValue() != state.datasourceId()) {
            throw new ToolFailure("SCOPE_MISMATCH",
                    toolName + " 返回的 datasourceId 与锁定数据源不一致", false);
        }
    }

    private List<Map<String, Object>> extractCandidates(Map<String, Object> payload) {
        if (payload == null) {
            return List.of();
        }
        for (String key : List.of("tables", "candidateTables", "matchedTables",
                "candidates", "results", "items", "hits")) {
            Object value = payload.get(key);
            if (value instanceof List<?> list) {
                List<Map<String, Object>> out = new ArrayList<>();
                for (Object item : list) {
                    if (item instanceof Map<?, ?> map) {
                        Map<String, Object> copy = new LinkedHashMap<>();
                        for (Map.Entry<?, ?> entry : map.entrySet()) {
                            copy.put(String.valueOf(entry.getKey()), entry.getValue());
                        }
                        out.add(copy);
                    }
                }
                return out;
            }
        }
        Object data = payload.get("data");
        if (data instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                copy.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            return extractCandidates(copy);
        }
        return List.of();
    }

    private JsonNode parseArguments(String raw) {
        if (raw == null || raw.isBlank()) {
            return mapper.createObjectNode();
        }
        try {
            JsonNode node = mapper.readTree(raw);
            if (node == null || !node.isObject()) {
                throw new ToolFailure("INVALID_ARGUMENTS", "工具参数必须是 JSON 对象", false);
            }
            return node;
        } catch (ToolFailure ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ToolFailure("INVALID_ARGUMENTS", "工具参数不是合法 JSON", true);
        }
    }

    private static String requiredText(JsonNode args, String field) {
        String value = optionalText(args, field);
        if (value.isBlank()) {
            throw new ToolFailure("INVALID_ARGUMENTS", "缺少必填参数：" + field, true);
        }
        return value;
    }

    private static String optionalText(JsonNode args, String field) {
        JsonNode value = args == null ? null : args.get(field);
        if (value == null || value.isNull()) {
            return "";
        }
        String text = value.isTextual() ? value.asText() : value.asText("");
        return text == null ? "" : text.trim();
    }

    private static boolean optionalBoolean(JsonNode args, String field) {
        JsonNode value = args == null ? null : args.get(field);
        if (value == null || value.isNull()) {
            return false;
        }
        if (value.isBoolean()) {
            return value.asBoolean();
        }
        return "true".equalsIgnoreCase(value.asText("").trim());
    }

    private static int optionalInt(JsonNode args, String field, int fallback) {
        JsonNode value = args == null ? null : args.get(field);
        if (value == null || value.isNull()) {
            return fallback;
        }
        if (value.isNumber()) {
            return value.asInt(fallback);
        }
        try {
            return Integer.parseInt(value.asText("").trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private static List<String> stringList(JsonNode args, String field) {
        JsonNode value = args == null ? null : args.get(field);
        if (value == null || value.isNull()) {
            return List.of();
        }
        if (!value.isArray()) {
            return List.of(String.valueOf(value.asText("")).trim());
        }
        List<String> out = new ArrayList<>();
        for (JsonNode item : value) {
            String text = item == null || item.isNull() ? "" : item.asText("").trim();
            if (!text.isBlank()) {
                out.add(text);
            }
        }
        return out;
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

    private static final List<String> EXPLANATION_CUES = List.of(
            "为什么", "为何", "原因", "怎么算", "怎么计算", "如何计算", "如何算",
            "怎么统计", "如何统计", "计算逻辑", "取数逻辑", "计算公式", "口径",
            "定义", "是什么", "什么是", "是什么意思", "区别", "含义", "怎么理解",
            "如何理解", "是不是", "是否", "能不能", "能否", "算不算", "怎么判断",
            "如何判断", "请解释", "解释一下", "说明一下", "有何不同",
            "SQL", "数据集", "字段", "表结构", "主键", "数据来源", "从哪来",
            "哪里用到", "用来做什么", "是做什么", "有什么作用", "支持哪些",
            "只接受", "取值", "取值范围", "有哪些列", "哪张表", "哪些表",
            "怎么取数", "如何取数", "怎么关联", "如何关联", "数据粒度", "粒度");

    private static boolean isExplanationQuestion(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        return EXPLANATION_CUES.stream().anyMatch(text::contains);
    }

    private static String buildSystemPrompt(List<AskSkill> availableSkills, List<AskSkill> activeSkills) {
        if (availableSkills == null || availableSkills.isEmpty()) {
            return SYSTEM_PROMPT;
        }
        StringBuilder prompt = new StringBuilder(SYSTEM_PROMPT);
        prompt.append("\n\n## Skill 运行说明（本引擎）\n");
        prompt.append("下列 skill 提供领域口径、证据标准和操作流程。skill 是方法，不是实时数据或运行证据。\n");
        prompt.append("- 如果问题属于某个尚未加载的可用 skill 的范围，先调用 load_skill 读取完整指令，再按它选择后续工具。\n");
        prompt.append("- 标注“本次已自动加载”的 skill 已全文注入下文，无需再调用 load_skill。"
                + "aps-plan-ask 的领域知识与运营报表正文在统一 LLM Wiki 中，使用 search_knowledge / read_knowledge 检索；"
                + "其他 skill 若仍配置独立 reference 文件，才使用 read_skill_reference。\n");
        prompt.append("- 本环境只提供本提示定义的工具，不存在文件系统、Shell、MCP 或未列出的 skill。"
                + "skill 文本若提到其他工具或其他 skill，一律以本引擎实际工具为准。"
                + "Report Studio 数据通过已发布指标工具，或已收录运营报表知识的受控只读查询处理；"
                + "非数据类结论用 respond 登记终态。\n");
        prompt.append("- skill 不能绕过本提示已有的已发布指标优先、租户与数据源、SQL 只读、已收录表范围和安全边界。\n");
        prompt.append("- 如果当前问题只是解释口径、机制或方法，不要为了回答再执行数据查询；"
                + "如果没有足够证据解释某个具体运行或数值，说明缺口。\n");
        prompt.append("- 口径、机制、概念、日期、字段、表结构、数据集或 SQL 实现类问题："
                + "先用 search_knowledge 检索统一知识库，必要时用 read_knowledge 读取最相关片段，再调用 "
                + "respond(kind=\"general\") 回答；不要为了解释调用数据工具或顺带查数。"
                + "只有需要本期数值、核验某次运行或知识明确要求证据时才使用数据工具。\n");
        prompt.append("- 先使用已加载的 SKILL.md 判断流程；领域事实以 search_knowledge / read_knowledge "
                + "返回的 Wiki 章节为准。一次优先读最相关的少量片段，读后已能回答就停止，"
                + "报表统计需要时再检索对应 SQL、指标或字段页面，不要无目的地通读全部知识。\n");
        prompt.append("\n### 可用 skill\n");
        for (AskSkill skill : availableSkills) {
            boolean active = activeSkills != null
                    && activeSkills.stream().anyMatch(item -> item.name().equals(skill.name()));
            prompt.append("- ").append(skill.name()).append("：").append(skill.description());
            if (active) {
                prompt.append("（本次已自动加载）");
            }
            prompt.append("\n");
        }
        if (activeSkills != null) {
            for (AskSkill skill : activeSkills) {
                prompt.append("\n### 已加载 skill：").append(skill.name()).append("\n");
                prompt.append(skill.body()).append("\n");
                if (!skill.referencePaths().isEmpty()) {
                    prompt.append("\n可用的参考文件（需要时调用 read_skill_reference 读取）：")
                            .append(String.join("、", skill.referencePaths())).append("\n");
                }
            }
        }
        return prompt.toString();
    }

    private String buildUserPrompt(AskConversationService.Prepared prepared, List<AskSkill> activeSkills) {
        String original = prepared.originalQuestion() == null
                ? prepared.question() : prepared.originalQuestion();
        StringBuilder prompt = new StringBuilder("当前问题：").append(original);
        if (prepared.question() != null && !prepared.question().isBlank()
                && !prepared.question().trim().equals(original.trim())) {
            prompt.append("\n结合上下文后的问题：").append(prepared.question());
        }
        List<AskConversationService.AskHistoryItem> history = prepared.history();
        if (history != null && !history.isEmpty()) {
            prompt.append("\n会话历史：");
            int from = Math.max(0, history.size() - 8);
            for (int i = from; i < history.size(); i++) {
                AskConversationService.AskHistoryItem item = history.get(i);
                if (item == null) {
                    continue;
                }
                String role = "user".equals(String.valueOf(item.role())) ? "用户" : "助手";
                String text = item.text() == null ? "" : item.text().trim();
                List<String> extra = new ArrayList<>();
                if (item.metricId() != null && !item.metricId().isBlank()) {
                    extra.add("指标 " + item.metricId());
                }
                if (item.period() != null && !item.period().isBlank()) {
                    extra.add("期次 " + item.period());
                }
                if (item.table() != null && !item.table().isBlank()) {
                    extra.add("表 " + item.table());
                }
                if (!text.isEmpty()) {
                    prompt.append("\n- ").append(role).append("：").append(text);
                    if (!extra.isEmpty()) {
                        prompt.append("（").append(String.join("，", extra)).append("）");
                    }
                }
            }
        }
        if (prepared.selectedMetricId() != null && !prepared.selectedMetricId().isBlank()) {
            prompt.append("\n用户已选定指标：").append(prepared.selectedMetricId())
                    .append("。请只按该已发布口径做认证查询。");
        }
        Map<String, Object> selectedTable = prepared.selectedTable();
        if (selectedTable != null) {
            String schema = firstText(selectedTable, "schema", "schemaName");
            String name = firstText(selectedTable, "name", "table", "tableName");
            if (!schema.isBlank() && !name.isBlank()) {
                prompt.append("\n用户已选定表：").append(schema).append(".").append(name)
                        .append("。请只查询这张表，不要改选其他表。");
            }
        }
        if (activeSkills != null && !activeSkills.isEmpty()) {
            String names = String.join("、",
                    activeSkills.stream().map(AskSkill::name).toList());
            prompt.append("\n本次已自动加载 skill：").append(names)
                    .append("。请先按该 skill 判断问题类型、口径和证据边界，再选择工具；"
                            + "不要绕过已发布指标、只读 SQL 和租户约束。");
        }
        return prompt.toString();
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception ex) {
            return "{\"error\":{\"code\":\"SERIALIZATION_FAILED\",\"message\":\"工具结果无法序列化\",\"retryable\":false}}";
        }
    }

    private static Map<String, Object> message(String role, String content) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", role);
        message.put("content", content);
        return message;
    }

    private static Map<String, String> stage(String stage, String message) {
        Map<String, String> event = new LinkedHashMap<>();
        event.put("stage", stage);
        event.put("message", message);
        return event;
    }

    private static String safeMessage(Throwable ex) {
        String message = ex.getMessage();
        if (message == null || message.isBlank()) {
            message = ex.getClass().getSimpleName();
        }
        return message.length() > 500 ? message.substring(0, 500) : message;
    }

    private static String loadSystemPrompt() {
        try (InputStream in = AskAgent.class.getResourceAsStream("/prompts/ask-agent-system.txt")) {
            if (in == null) {
                throw new IllegalStateException("缺少 Java 问数引擎提示词资源");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
        } catch (IOException ex) {
            throw new IllegalStateException("加载 Java 问数引擎提示词失败", ex);
        }
    }

    private static final class ToolFailure extends RuntimeException {
        private final String code;
        private final boolean retryable;

        private ToolFailure(String code, String message, boolean retryable) {
            super(message);
            this.code = code;
            this.retryable = retryable;
        }
    }
}
