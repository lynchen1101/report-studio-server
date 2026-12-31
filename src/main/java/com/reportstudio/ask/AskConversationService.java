package com.reportstudio.ask;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import com.reportstudio.observability.AskMetrics;
import com.reportstudio.observability.RequestContext;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

@Service
public class AskConversationService {
    private static final Logger LOG = LoggerFactory.getLogger(AskConversationService.class);

    private final AskDataService askData;
    private final AskExploreService explore;
    private final AskAgentClient agent;
    private final AskHistoryService history;
    private final AskDocumentService documents;
    private final AskMetrics metrics;
    private final AskAgent javaAgent;
    private final AskSkillRegistry skillRegistry;
    private final String engine;
    private final int javaCanaryPercent;

    public AskConversationService(AskDataService askData,
                                  @Lazy AskExploreService explore,
                                  AskAgentClient agent,
                                  AskHistoryService history,
                                  AskDocumentService documents,
                                  AskMetrics metrics) {
        this(askData, explore, agent, history, documents, metrics, null, "python", 0);
    }

    public AskConversationService(AskDataService askData,
                                  @Lazy AskExploreService explore,
                                  AskAgentClient agent,
                                  AskHistoryService history,
                                  AskDocumentService documents,
                                  AskMetrics metrics,
                                  @Lazy AskAgent javaAgent,
                                  @Value("${report-studio.ask.engine:python}") String engine) {
        this(askData, explore, agent, history, documents, metrics,
                javaAgent, engine, 0);
    }

    public AskConversationService(AskDataService askData,
                                  @Lazy AskExploreService explore,
                                  AskAgentClient agent,
                                  AskHistoryService history,
                                  AskDocumentService documents,
                                  AskMetrics metrics,
                                  @Lazy AskAgent javaAgent,
                                  @Value("${report-studio.ask.engine:python}") String engine,
                                  @Value("${report-studio.ask.java-canary-percent:0}") int javaCanaryPercent) {
        this(askData, explore, agent, history, documents, metrics, javaAgent, engine, javaCanaryPercent, null);
    }

    @Autowired
    public AskConversationService(AskDataService askData,
                                  @Lazy AskExploreService explore,
                                  AskAgentClient agent,
                                  AskHistoryService history,
                                  AskDocumentService documents,
                                  AskMetrics metrics,
                                  @Lazy AskAgent javaAgent,
                                  @Value("${report-studio.ask.engine:python}") String engine,
                                  @Value("${report-studio.ask.java-canary-percent:0}") int javaCanaryPercent,
                                  AskSkillRegistry skillRegistry) {
        this.askData = askData;
        this.explore = explore;
        this.agent = agent;
        this.history = history;
        this.documents = documents;
        this.metrics = metrics;
        this.javaAgent = javaAgent;
        this.skillRegistry = skillRegistry;
        this.engine = engine == null ? "python" : engine.trim().toLowerCase(Locale.ROOT);
        this.javaCanaryPercent = Math.max(0, Math.min(100, javaCanaryPercent));
    }

    public Map<String, Object> answer(AskTurn turn) {
        return answer(turn, stage -> {
        });
    }

    public Map<String, Object> answer(AskTurn turn, Consumer<Map<String, String>> stages) {
        if (turn == null || turn.question() == null || turn.question().isBlank()) {
            throw new IllegalArgumentException("请输入业务问题");
        }
        long started = System.nanoTime();
        metrics.increment("ask.requests");
        AskQueryContext.apply(turn.datasourceId(), turn.tenantId(), turn.semanticVersion());
        try {
            return answerInContext(turn, stages);
        } finally {
            AskQueryContext.clear();
            metrics.recordDuration("ask.duration", (System.nanoTime() - started) / 1_000_000L);
        }
    }

    private Map<String, Object> answerInContext(AskTurn turn, Consumer<Map<String, String>> stages) {
        stages.accept(stage("connect", "正在锁定数据源、租户和语义版本"));
        if (Boolean.TRUE.equals(turn.confirmSql()) && turn.sql() != null && !turn.sql().isBlank()) {
            stages.accept(stage("execute", "正在执行已确认的探索 SQL"));
            Prepared prepared = prepare(turn);
            Map<String, Object> confirmed = explore.confirm(
                    prepared.originalQuestion(),
                    turn.sql(),
                    prepared.semanticVersion(),
                    turn.previewId()
            );
            documents.attach(confirmed, prepared.originalQuestion());
            confirmed.put("conversationId", prepared.conversationId());
            confirmed.put("resolvedQuestion", prepared.question());
            stages.accept(stage("reuse", "正在保存本次问数结果"));
            return persist(turn, prepared, confirmed);
        }
        stages.accept(stage("understand", "正在确认问数范围和可用知识"));
        Prepared prepared = prepare(turn);
        boolean skillMatched = matchesSkill(prepared.originalQuestion())
                || matchesSkill(prepared.question());
        if (prepared.clarification() != null) {
            stages.accept(stage("review", "需要先确认查询对象"));
            stages.accept(stage("reuse", "正在保存本次问数结果"));
            return persist(turn, prepared, prepared.clarification());
        }
        stages.accept(stage("understand", skillMatched
                ? "正在核对已发布口径和运营报表知识"
                : "正在核对已发布口径"));
        stages.accept(stage("plan", "正在规划认证查询或报表查询"));
        Map<String, Object> answer;
        boolean canaryJava = !"java".equals(engine)
                && javaAgent != null
                && javaAgent.enabled()
                && AskEngineCanary.inCanary(
                        prepared.conversationId(), prepared.history(), javaCanaryPercent);
        boolean javaMode = "java".equals(engine) || canaryJava;
        if (canaryJava) {
            metrics.increment("ask.engine.canary.java");
        }
        if (javaMode && javaAgent != null && javaAgent.enabled()) {
            metrics.increment("ask.agent.calls");
            metrics.increment("ask.engine.java.calls");
            try {
                stages.accept(stage("execute", "正在由 Java 问数引擎规划并执行查询"));
                answer = javaAgent.ask(prepared, stages);
            } catch (RuntimeException ex) {
                metrics.increment("ask.engine.java.fallback");
                LOG.warn("Java 问数引擎失败，回退到确定性 Java 语义查询：{}", ex.getMessage(), ex);
                stages.accept(stage("execute", "规划层暂不可用，正在回退到语义查询"));
                answer = deterministicJavaFallback(prepared);
            }
        } else if (javaMode) {
            stages.accept(stage("execute", prepared.selectedTable() == null
                    ? "正在按已发布语义查询" : "正在处理已选对象"));
            answer = deterministicJavaFallback(prepared);
        } else if (agent.enabled()) {
            metrics.increment("ask.agent.calls");
            try {
                stages.accept(stage("execute", "正在按规划执行查询"));
                answer = agent.ask(prepared);
            } catch (AskAgentClient.AgentCallException ex) {
                metrics.increment("ask.agent.fallback");
                if (!ex.errorCode().isBlank()) {
                    metrics.increment("ask.agent.error." + ex.errorCode());
                }
                LOG.warn("问数 Agent 调用失败，回退到 Java 语义查询：status={}, errorCode={}, retryable={}, requestId={}, message={}",
                        ex.status(), ex.errorCode(), ex.retryable(), ex.requestId(), ex.getMessage());
                stages.accept(stage("execute", "规划层暂不可用，正在回退到语义查询"));
                Prepared fallback = prepare(turn, true);
                prepared = fallback;
                answer = fallback.clarification() != null ? fallback.clarification() : javaAsk(fallback);
            } catch (RuntimeException ex) {
                metrics.increment("ask.agent.fallback");
                metrics.increment("ask.agent.error.UNKNOWN");
                LOG.warn("问数 Agent 调用异常，回退到 Java 语义查询：{}", ex.getMessage(), ex);
                stages.accept(stage("execute", "规划层暂不可用，正在回退到语义查询"));
                Prepared fallback = prepare(turn, true);
                prepared = fallback;
                answer = fallback.clarification() != null ? fallback.clarification() : javaAsk(fallback);
            }
        } else {
            metrics.increment("ask.java.calls");
            stages.accept(stage("execute", prepared.selectedTable() == null ? "正在按已发布语义查询" : "正在处理已选对象"));
            answer = javaAsk(prepared);
        }
        if (!javaMode) {
            answer = recoverUnmatched(prepared, answer, stages);
        }
        answer = coerceSqlConfirm(prepared, answer);
        answer = adaptClarifications(answer);
        if (Boolean.TRUE.equals(answer.get("needsSqlConfirm")) || Boolean.TRUE.equals(answer.get("needsClarification"))) {
            stages.accept(stage("review", Boolean.TRUE.equals(answer.get("needsSqlConfirm"))
                    ? "请确认只读 SQL 后再执行"
                    : "需要确认统计对象和口径"));
        }
        answer.put("conversationId", prepared.conversationId());
        answer.put("resolvedQuestion", prepared.question());
        if (prepared.selectedTable() != null) {
            answer.put("selectedTable", prepared.selectedTable());
        }
        stages.accept(stage("reuse", "正在保存本次问数结果"));
        return persist(turn, prepared, answer);
    }

    private Map<String, Object> persist(AskTurn turn, Prepared prepared, Map<String, Object> answer) {
        if (answer.get("kind") == null) {
            answer.put("kind", inferKind(answer));
        }
        String requestId = RequestContext.current();
        if (requestId != null && !requestId.isBlank()) {
            answer.put("requestId", requestId);
        }
        String userText = prepared.originalQuestion();
        if (Boolean.TRUE.equals(turn.confirmSql())) {
            userText = "确认执行探索 SQL";
        } else if (turn.clarification() != null && turn.clarification().id() != null && !turn.clarification().id().isBlank()) {
            userText = "选择：" + turn.clarification().id();
        }
        try {
            return history.saveTurn(prepared.conversationId(), userText, answer);
        } catch (RuntimeException ignored) {
            return answer;
        }
    }

    static String inferKind(Map<String, Object> answer) {
        if (answer == null) {
            return AnswerKind.UNRESOLVED.value();
        }
        if (Boolean.TRUE.equals(answer.get("needsSqlConfirm"))) {
            return AnswerKind.EXPLORATORY.value();
        }
        if (Boolean.TRUE.equals(answer.get("needsClarification"))) {
            return AnswerKind.CLARIFICATION.value();
        }
        if (Boolean.TRUE.equals(answer.get("fromDocuments"))) {
            return AnswerKind.GENERAL.value();
        }
        if (Boolean.TRUE.equals(answer.get("certified"))) {
            return AnswerKind.CERTIFIED.value();
        }
        if (Boolean.TRUE.equals(answer.get("matched"))) {
            return AnswerKind.EXPLORATORY.value();
        }
        if (Boolean.TRUE.equals(answer.get("needsExploration"))) {
            return AnswerKind.UNRESOLVED.value();
        }
        return AnswerKind.GENERAL.value();
    }

    private Map<String, Object> recoverUnmatched(Prepared prepared, Map<String, Object> answer,
                                                 Consumer<Map<String, String>> stages) {
        if (!needsMoreExploration(answer, explore.canExplore())) {
            return answer;
        }
        stages.accept(stage("execute", "正在按元数据探索查询"));
        try {
            Map<String, Object> explored = prepared.selectedTable() == null
                    ? explore.answer(prepared.originalQuestion(), prepared.semanticVersion())
                    : explore.answer(
                    prepared.originalQuestion(),
                    prepared.semanticVersion(),
                    String.valueOf(prepared.selectedTable().get("schema")),
                    String.valueOf(prepared.selectedTable().get("name"))
            );
            if (explored != null && explored.get("sql") != null && !String.valueOf(explored.get("sql")).isBlank()) {
                return explored;
            }
        } catch (RuntimeException ignored) {
            // 探索查询失败时改为引导确认，避免把未命中口径当成最终回答。
        }
        stages.accept(stage("review", "需要确认统计对象和口径"));
        if (prepared.selectedTable() != null) {
            return explore.guide(
                    prepared.originalQuestion(),
                    prepared.semanticVersion(),
                    String.valueOf(prepared.selectedTable().get("schema")),
                    String.valueOf(prepared.selectedTable().get("name"))
            );
        }
        return explore.guide(prepared.originalQuestion(), prepared.semanticVersion());
    }

    private Map<String, Object> coerceSqlConfirm(Prepared prepared, Map<String, Object> answer) {
        if (answer == null || Boolean.TRUE.equals(answer.get("certified")) || Boolean.TRUE.equals(answer.get("needsSqlConfirm"))
                || Boolean.TRUE.equals(answer.get("fromDocuments"))
                || AnswerKind.REPORT_QUERY.value().equals(String.valueOf(answer.get("kind")))
                || AnswerKind.WORKBENCH_QUERY.value().equals(String.valueOf(answer.get("kind")))) {
            return answer;
        }
        Object sql = answer.get("sql");
        if (sql == null || String.valueOf(sql).isBlank()) {
            return answer;
        }
        Object rows = answer.get("rows");
        boolean emptyRows = !(rows instanceof List<?> list) || list.isEmpty();
        if (!emptyRows) {
            return answer;
        }
        try {
            Map<String, Object> pending = explore.preview(String.valueOf(sql));
            pending.put("question", prepared.originalQuestion());
            pending.put("semanticVersion", prepared.semanticVersion());
            pending.put("formula", answer.getOrDefault("formula", "语义层未覆盖，按数据源元数据生成只读 SQL"));
            return pending;
        } catch (RuntimeException ignored) {
            return answer;
        }
    }

    static boolean needsMoreExploration(Map<String, Object> answer) {
        return needsMoreExploration(answer, false);
    }

    static boolean needsMoreExploration(Map<String, Object> answer, boolean serverCanExplore) {
        if (answer == null || Boolean.TRUE.equals(answer.get("needsClarification"))) {
            return false;
        }
        if (Boolean.TRUE.equals(answer.get("needsSqlConfirm"))) {
            return false;
        }
        if (Boolean.TRUE.equals(answer.get("fromDocuments"))) {
            return false;
        }
        String kind = answer.get("kind") == null ? "" : String.valueOf(answer.get("kind")).trim();
        if (!kind.isEmpty()) {
            if ("unresolved".equals(kind)) {
                return true;
            }
            if ("not_found".equals(kind)) {
                return !Boolean.TRUE.equals(answer.get("explorationAvailable")) && serverCanExplore;
            }
            return false;
        }
        if (Boolean.TRUE.equals(answer.get("matched")) && answer.get("sql") != null
                && !String.valueOf(answer.get("sql")).isBlank()) {
            return false;
        }
        if (Boolean.TRUE.equals(answer.get("needsExploration"))) {
            return true;
        }
        String text = String.valueOf(answer.getOrDefault("conclusion", ""));
        return text.contains("还没有对上已建设的指标口径")
                || text.contains("请换一种问法")
                || text.contains("未命中已发布指标");
    }

    static Map<String, Object> adaptClarifications(Map<String, Object> answer) {
        if (answer == null || !"clarification".equals(String.valueOf(answer.get("kind")))) {
            return answer;
        }
        if (answer.get("clarifications") instanceof List<?> existing && !existing.isEmpty()) {
            return answer;
        }
        if (!(answer.get("candidates") instanceof List<?> candidates)) {
            return answer;
        }
        List<Map<String, Object>> options = new ArrayList<>();
        for (Object item : candidates) {
            if (!(item instanceof Map<?, ?> candidate)) {
                continue;
            }
            String schema = text(candidate.get("schema"));
            String name = text(candidate.get("name"));
            if (schema.isBlank() || name.isBlank()) {
                continue;
            }
            Map<String, Object> option = new LinkedHashMap<>();
            option.put("type", "table");
            option.put("id", schema + "." + name);
            option.put("schema", schema);
            option.put("name", name);
            option.put("title", schema + "." + name);
            String subtitle = tableSubtitle(candidate);
            if (!subtitle.isBlank()) {
                option.put("subtitle", subtitle);
            }
            options.add(option);
            if (options.size() >= 4) {
                break;
            }
        }
        if (!options.isEmpty()) {
            answer.put("clarifications", options);
        }
        return answer;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private boolean matchesSkill(String question) {
        if (skillRegistry == null || question == null || question.isBlank()) {
            return false;
        }
        try {
            return !skillRegistry.matching(question).isEmpty();
        } catch (RuntimeException ex) {
            LOG.warn("匹配问数 skill 失败，按无 skill 处理：{}", ex.getMessage());
            return false;
        }
    }

    Prepared prepare(AskTurn turn) {
        // 旧 Java 启发式澄清只在没有任何 Agent 规划器可用时启用。
        // Java 引擎成为默认且 Python agent-url 被清空后，不能再走这套前置澄清，
        // 否则认证指标问题会在进入 Java 引擎前被旧启发式截成 clarification。
        boolean legacyHeuristics = !agent.enabled()
                && !"java".equals(engine)
                && (javaAgent == null || !javaAgent.enabled());
        return prepare(turn, legacyHeuristics);
    }

    Prepared prepare(AskTurn turn, boolean legacyHeuristics) {
        String conversationId = turn.conversationId() == null || turn.conversationId().isBlank()
                ? UUID.randomUUID().toString().replace("-", "").substring(0, 16)
                : turn.conversationId().trim();
        String original = turn.question().trim();
        // Keep follow-up enrichment for both the Agent and the Java fallback paths.
        // The Agent owns clarification decisions; legacy pre-clarification remains
        // only for the server-side planner.
        String rewritten = rewrite(original, turn.history());
        SemanticCatalog catalog = askData.lockedCatalog(turn.semanticVersion());
        String selectedMetric = null;
        Map<String, Object> selectedTable = null;
        if (turn.clarification() != null && turn.clarification().type() != null) {
            String type = turn.clarification().type().trim().toLowerCase(Locale.ROOT);
            if ("metric".equals(type) && turn.clarification().id() != null && !turn.clarification().id().isBlank()) {
                catalog.require(turn.clarification().id());
                selectedMetric = turn.clarification().id();
                rewritten = catalog.require(selectedMetric).title() + "。" + rewritten;
            } else if ("table".equals(type)) {
                selectedTable = selectedTable(turn.clarification());
                rewritten = "查询表 " + selectedTable.get("schema") + "." + selectedTable.get("name") + "。" + rewritten;
            } else if ("time".equals(type) && turn.clarification().id() != null) {
                rewritten = rewritten + "。" + timePhrase(turn.clarification().id());
            }
        }
        if (legacyHeuristics) {
            if (selectedMetric == null && selectedTable == null && !isCapabilityQuestion(original) && !isFollowUp(original, turn.history())) {
                Map<String, Object> clarification = detectClarification(original, rewritten, catalog, conversationId);
                if (clarification != null) {
                    return new Prepared(conversationId, original, rewritten, turn.semanticVersion(), turn.history(),
                            null, null, clarification, turn.datasourceId(), turn.tenantId());
                }
            }
        }
        if (selectedMetric == null && selectedTable == null && isFollowUp(original, turn.history())) {
            AskHistoryItem last = lastAssistant(turn.history());
            if (last != null && last.metricId() != null && !last.metricId().isBlank()) {
                selectedMetric = last.metricId();
            } else if (last != null && last.table() != null && last.table().contains(".")) {
                String[] parts = last.table().split("\\.", 2);
                selectedTable = Map.of("schema", parts[0], "name", parts[1]);
            }
        }
        return new Prepared(conversationId, original, rewritten, turn.semanticVersion(), turn.history(),
                selectedMetric, selectedTable, null, turn.datasourceId(), turn.tenantId());
    }

    private Map<String, Object> javaAsk(Prepared prepared) {
        if (prepared.selectedTable() != null) {
            try {
                Map<String, Object> explored = explore.answer(
                        prepared.question(),
                        prepared.semanticVersion(),
                        String.valueOf(prepared.selectedTable().get("schema")),
                        String.valueOf(prepared.selectedTable().get("name"))
                );
                if (explored != null) {
                    return explored;
                }
            } catch (RuntimeException ignored) {
                // 选定表后仍查不出结果时，继续引导确认口径。
            }
            return explore.guide(
                    prepared.originalQuestion(),
                    prepared.semanticVersion(),
                    String.valueOf(prepared.selectedTable().get("schema")),
                    String.valueOf(prepared.selectedTable().get("name"))
            );
        }
        return askData.ask(prepared.question(), prepared.semanticVersion(), prepared.selectedMetricId());
    }

    /**
     * Java 引擎出现基础设施异常时的确定性兜底：只做已发布口径的规则匹配与确定性编译查询，
     * 不再切换到第二套 LLM 规划器（旧 explore.answer 单次生成路径）。
     */
    private Map<String, Object> deterministicJavaFallback(Prepared prepared) {
        try {
            SemanticCatalog view = askData.lockedCatalog(prepared.semanticVersion());
            Map<String, Object> answer;
            if (prepared.selectedTable() != null) {
                String schema = text(prepared.selectedTable().get("schema"));
                String table = text(prepared.selectedTable().get("name"));
                answer = schema.isBlank() || table.isBlank()
                        ? explore.guide(prepared.originalQuestion(), view.version())
                        : explore.guide(prepared.originalQuestion(), view.version(), schema, table);
            } else {
                answer = askData.previewQuestion(
                        view, prepared.question(), prepared.selectedMetricId());
            }
            if (answer == null) {
                answer = new LinkedHashMap<>();
            }
            answer.putIfAbsent("semanticVersion", view.version());
            answer.put("runtime", "java-fallback");
            return answer;
        } catch (RuntimeException ex) {
            LOG.warn("Java 确定性回退失败：{}", ex.getMessage(), ex);
            Map<String, Object> fallback = new LinkedHashMap<>();
            fallback.put("queryId", "");
            fallback.put("question", prepared.originalQuestion());
            fallback.put("matched", false);
            fallback.put("certified", false);
            fallback.put("llmEnabled", true);
            fallback.put("runtime", "java-fallback");
            fallback.put("semanticVersion", prepared.semanticVersion());
            fallback.put("kind", AnswerKind.UNRESOLVED.value());
            fallback.put("explorationAvailable", false);
            fallback.put("needsExploration", false);
            fallback.put("conclusion", "问数服务暂不可用，请稍后重试。");
            return fallback;
        }
    }

    private Map<String, Object> detectClarification(String original, String rewritten, SemanticCatalog catalog, String conversationId) {
        List<Map<String, Object>> metricOptions = metricOptions(rewritten, catalog);
        if (metricOptions.size() >= 2) {
            return clarificationAnswer(original, conversationId, catalog.version(),
                    "这个问题可能对应多个已发布指标，请先选择要查询的口径。", metricOptions);
        }
        if (metricOptions.size() == 1 && scoreMetric(catalog, metricOptions.get(0), rewritten) >= 40) {
            return null;
        }
        if (explicitTable(original) != null) {
            return null;
        }
        List<Map<String, Object>> tableOptions = tableOptions(rewritten);
        if (tableOptions.size() >= 2) {
            return clarificationAnswer(original, conversationId, catalog.version(),
                    "这个问题可能对应多张表，请先选择要查询的对象。", tableOptions);
        }
        List<Map<String, Object>> timeOptions = timeOptions(original);
        if (timeOptions.size() >= 2) {
            return clarificationAnswer(original, conversationId, catalog.version(),
                    "这个问题里的时间口径不唯一，请先选择统计时间。", timeOptions);
        }
        return null;
    }

    private List<Map<String, Object>> metricOptions(String question, SemanticCatalog catalog) {
        List<SemanticCatalog.Metric> ranked = new ArrayList<>();
        Map<String, Integer> scores = new LinkedHashMap<>();
        for (SemanticCatalog.Metric metric : catalog.metrics()) {
            int score = catalog.score(metric, question);
            if (score >= 20) {
                ranked.add(metric);
                scores.put(metric.id(), score);
            }
        }
        ranked.sort((a, b) -> Integer.compare(scores.get(b.id()), scores.get(a.id())));
        if (ranked.size() < 2) {
            return List.of();
        }
        int best = scores.get(ranked.get(0).id());
        int second = scores.get(ranked.get(1).id());
        if (best >= 40 && best - second >= 15) {
            return List.of();
        }
        List<Map<String, Object>> options = new ArrayList<>();
        for (SemanticCatalog.Metric metric : ranked.stream().limit(4).toList()) {
            Map<String, Object> option = new LinkedHashMap<>();
            option.put("type", "metric");
            option.put("id", metric.id());
            option.put("title", metric.title());
            option.put("subtitle", metric.formula());
            options.add(option);
        }
        return options;
    }

    private int scoreMetric(SemanticCatalog catalog, Map<String, Object> option, String question) {
        return catalog.score(catalog.require(String.valueOf(option.get("id"))), question);
    }

    private List<Map<String, Object>> tableOptions(String question) {
        Map<String, Object> found = explore.search(question);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tables = (List<Map<String, Object>>) found.getOrDefault("tables", List.of());
        if (tables.size() < 2) {
            return List.of();
        }
        int best = scoreOf(tables.get(0));
        int second = scoreOf(tables.get(1));
        if (best < 40 || second < 40) {
            return List.of();
        }
        if (best - second >= 30 && best >= 70) {
            return List.of();
        }
        List<Map<String, Object>> options = new ArrayList<>();
        for (Map<String, Object> table : tables) {
            if (scoreOf(table) < Math.max(40, best - 8)) {
                continue;
            }
            if (options.size() >= 4) {
                break;
            }
            Map<String, Object> option = new LinkedHashMap<>();
            option.put("type", "table");
            option.put("id", table.get("schema") + "." + table.get("name"));
            option.put("schema", table.get("schema"));
            option.put("name", table.get("name"));
            option.put("title", table.get("schema") + "." + table.get("name"));
            option.put("subtitle", tableSubtitle(table));
            options.add(option);
        }
        return options.size() >= 2 ? options : List.of();
    }

    private static String tableSubtitle(Map<?, ?> table) {
        String comment = table.get("comment") == null ? "" : String.valueOf(table.get("comment"));
        Object matchedRaw = table.get("matchedColumns");
        if (matchedRaw instanceof List<?> columns && !columns.isEmpty()) {
            List<String> fields = new ArrayList<>();
            for (Object item : columns) {
                if (item instanceof Map<?, ?> column && column.get("name") != null) {
                    String name = String.valueOf(column.get("name")).trim();
                    if (!name.isBlank()) {
                        fields.add(name);
                    }
                }
                if (fields.size() >= 3) {
                    break;
                }
            }
            if (!fields.isEmpty()) {
                return (comment.isBlank() ? "匹配字段 " : comment + " · ") + String.join("、", fields);
            }
        }
        return comment.isBlank() ? "表名或注释匹配" : comment;
    }

    private static List<Map<String, Object>> timeOptions(String question) {
        boolean current = question.contains("本期") || question.contains("最新") || question.contains("当前");
        boolean lastMonth = question.contains("上月") || question.contains("上个月");
        boolean thisMonth = question.contains("本月") || question.contains("这个月");
        List<Map<String, Object>> options = new ArrayList<>();
        if (current && lastMonth) {
            options.add(timeOption("current", "本期 / 最新期次", "按指标最新完整期次统计"));
            options.add(timeOption("last_month", "上月", "按上一个自然月统计"));
        } else if (thisMonth && lastMonth) {
            options.add(timeOption("this_month", "本月", "按当前自然月统计"));
            options.add(timeOption("last_month", "上月", "按上一个自然月统计"));
        }
        return options;
    }

    private static Map<String, Object> timeOption(String id, String title, String subtitle) {
        Map<String, Object> option = new LinkedHashMap<>();
        option.put("type", "time");
        option.put("id", id);
        option.put("title", title);
        option.put("subtitle", subtitle);
        return option;
    }

    private static String timePhrase(String id) {
        return switch (id) {
            case "last_month" -> "按上月统计";
            case "this_month" -> "按本月统计";
            default -> "按本期最新期次统计";
        };
    }

    static String rewrite(String question, List<AskHistoryItem> history) {
        if (!isFollowUp(question, history)) {
            return question;
        }
        AskHistoryItem lastUser = lastUser(history);
        AskHistoryItem lastAssistant = lastAssistant(history);
        StringBuilder rewritten = new StringBuilder();
        if (lastUser != null && lastUser.text() != null && !lastUser.text().isBlank()) {
            rewritten.append(lastUser.text().trim());
        }
        if (lastAssistant != null) {
            if (lastAssistant.metricId() != null && !lastAssistant.metricId().isBlank()) {
                rewritten.append("。指标 ").append(lastAssistant.metricId());
            }
            if (lastAssistant.period() != null && !lastAssistant.period().isBlank()) {
                rewritten.append("。期次 ").append(lastAssistant.period());
            }
            if (lastAssistant.table() != null && !lastAssistant.table().isBlank()) {
                rewritten.append("。表 ").append(lastAssistant.table());
            }
        }
        rewritten.append("。补充：").append(question.trim());
        return rewritten.toString();
    }

    static boolean isFollowUp(String question, List<AskHistoryItem> history) {
        if (history == null || history.isEmpty() || question == null) {
            return false;
        }
        if (lastAssistant(history) == null && lastUser(history) == null) {
            return false;
        }
        if (isCapabilityQuestion(question)) {
            return false;
        }
        String text = question.replace("？", "").replace("?", "").trim();
        return text.startsWith("按")
                || text.startsWith("再")
                || text.startsWith("换成")
                || text.startsWith("改成")
                || text.startsWith("那就")
                || text.contains("拆开")
                || text.contains("明细")
                || text.contains("上月")
                || text.contains("本月")
                || text.endsWith("呢");
    }

    private static boolean isCapabilityQuestion(String question) {
        String text = question == null ? "" : question.replace("？", "").replace("?", "").trim();
        return text.contains("你能做什么")
                || text.contains("你会什么")
                || text.contains("可以问什么")
                || text.contains("能问什么")
                || text.contains("怎么用")
                || text.contains("如何提问")
                || text.equals("帮助")
                || text.equalsIgnoreCase("help");
    }

    private static String explicitTable(String question) {
        if (question == null) {
            return null;
        }
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("(?i)\\b([a-z_][a-z0-9_]*)\\.([a-z_][a-z0-9_]*)\\b")
                .matcher(question);
        return matcher.find() ? matcher.group(1) + "." + matcher.group(2) : null;
    }

    private Map<String, Object> clarificationAnswer(String question,
                                                   String conversationId,
                                                   String version,
                                                   String conclusion,
                                                   List<Map<String, Object>> options) {
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("queryId", "");
        answer.put("question", question);
        answer.put("askedAt", Instant.now().toString());
        answer.put("matched", false);
        answer.put("certified", false);
        answer.put("kind", AnswerKind.CLARIFICATION.value());
        answer.put("needsClarification", true);
        answer.put("conversationId", conversationId);
        answer.put("semanticVersion", version);
        answer.put("conclusion", conclusion);
        answer.put("clarifications", options);
        return answer;
    }

    private static Map<String, Object> selectedTable(AskClarification clarification) {
        String schema = clarification.schema();
        String name = clarification.name();
        if ((schema == null || schema.isBlank() || name == null || name.isBlank())
                && clarification.id() != null && clarification.id().contains(".")) {
            String[] parts = clarification.id().split("\\.", 2);
            schema = parts[0];
            name = parts[1];
        }
        if (schema == null || schema.isBlank() || name == null || name.isBlank()) {
            throw new IllegalArgumentException("请选择要查询的表");
        }
        Map<String, Object> table = new LinkedHashMap<>();
        table.put("schema", schema);
        table.put("name", name);
        return table;
    }

    private static AskHistoryItem lastUser(List<AskHistoryItem> history) {
        if (history == null) {
            return null;
        }
        for (int i = history.size() - 1; i >= 0; i--) {
            AskHistoryItem item = history.get(i);
            if (item != null && "user".equals(item.role())) {
                return item;
            }
        }
        return null;
    }

    private static AskHistoryItem lastAssistant(List<AskHistoryItem> history) {
        if (history == null) {
            return null;
        }
        for (int i = history.size() - 1; i >= 0; i--) {
            AskHistoryItem item = history.get(i);
            if (item != null && "assistant".equals(item.role())) {
                return item;
            }
        }
        return null;
    }

    private static int scoreOf(Map<String, Object> hit) {
        Object score = hit.get("score");
        return score instanceof Number number ? number.intValue() : 0;
    }

    private static Map<String, String> stage(String stage, String message) {
        Map<String, String> event = new LinkedHashMap<>();
        event.put("stage", stage);
        event.put("message", message);
        return event;
    }

    public record AskTurn(
            String question,
            String semanticVersion,
            String conversationId,
            List<AskHistoryItem> history,
            AskClarification clarification,
            Long datasourceId,
            String tenantId,
            Boolean confirmSql,
            String sql,
            String previewId
    ) {
    }

    public record AskHistoryItem(
            String role,
            String text,
            String metricId,
            String period,
            String sql,
            String table,
            Boolean certified
    ) {
    }

    public record AskClarification(String type, String id, String schema, String name) {
    }

    record Prepared(
            String conversationId,
            String originalQuestion,
            String question,
            String semanticVersion,
            List<AskHistoryItem> history,
            String selectedMetricId,
            Map<String, Object> selectedTable,
            Map<String, Object> clarification,
            Long datasourceId,
            String tenantId
    ) {
    }
}
