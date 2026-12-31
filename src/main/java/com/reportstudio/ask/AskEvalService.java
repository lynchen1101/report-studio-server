package com.reportstudio.ask;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.reportstudio.observability.RequestContext;
import com.reportstudio.sql.SqlGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@Service
public class AskEvalService {
    private static final Logger LOG = LoggerFactory.getLogger(AskEvalService.class);

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final AskDataService askData;
    private final AskAgentClient agent;
    private final AskAgent javaAgent;
    private final String defaultEngine;
    private final ThreadPoolTaskExecutor evalExecutor;

    public AskEvalService(JdbcTemplate jdbc, ObjectMapper mapper, AskDataService askData, AskAgentClient agent,
                          AskAgent javaAgent,
                          @Value("${report-studio.ask.engine:python}") String defaultEngine,
                          @Qualifier("askEvalExecutor") ThreadPoolTaskExecutor evalExecutor) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.askData = askData;
        this.agent = agent;
        this.javaAgent = javaAgent;
        this.defaultEngine = normalizeConfiguredEngine(defaultEngine);
        this.evalExecutor = evalExecutor;
    }

    public List<Map<String, Object>> listCases() {
        seedIfEmpty();
        seedKindCasesIfMissing();
        return jdbc.query("""
                SELECT id, question, expect_metric_id, expect_kind, enabled
                FROM rs_ask_eval_case
                ORDER BY id
                """, (rs, index) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getString("id"));
            row.put("question", rs.getString("question"));
            row.put("expectMetricId", rs.getString("expect_metric_id"));
            row.put("expectKind", rs.getString("expect_kind"));
            row.put("enabled", rs.getBoolean("enabled"));
            return row;
        });
    }

    public List<Map<String, Object>> listRuns() {
        return jdbc.query("""
                SELECT id, started_at, finished_at, total, passed
                FROM rs_ask_eval_run
                ORDER BY started_at DESC
                LIMIT 20
                """, (rs, index) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getString("id"));
            row.put("startedAt", String.valueOf(rs.getTimestamp("started_at")));
            row.put("finishedAt", rs.getTimestamp("finished_at") == null ? null : String.valueOf(rs.getTimestamp("finished_at")));
            row.put("total", rs.getInt("total"));
            row.put("passed", rs.getInt("passed"));
            return row;
        });
    }

    public Map<String, Object> getRun(String id) {
        List<Map<String, Object>> rows = jdbc.query("""
                SELECT id, started_at, finished_at, total, passed, detail_json
                FROM rs_ask_eval_run
                WHERE id = ?
                """, (rs, index) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getString("id"));
            row.put("startedAt", String.valueOf(rs.getTimestamp("started_at")));
            row.put("finishedAt", rs.getTimestamp("finished_at") == null ? null : String.valueOf(rs.getTimestamp("finished_at")));
            row.put("total", rs.getInt("total"));
            row.put("passed", rs.getInt("passed"));
            row.put("cases", readJson(rs.getString("detail_json")));
            return row;
        }, id);
        if (rows.isEmpty()) {
            throw new java.util.NoSuchElementException("评测记录不存在");
        }
        return rows.get(0);
    }

    public Map<String, Object> run() {
        return run(null);
    }

    public Map<String, Object> run(String requestedEngine) {
        String engine = normalizeEngine(requestedEngine, defaultEngine);
        List<Map<String, Object>> cases = enabledCases();
        String runId = createRun(cases);
        List<Map<String, Object>> details = evaluateCases(cases, engine);
        int passed = passedCount(details);
        finishRun(runId, cases.size(), passed, details);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", runId);
        result.put("engine", engine);
        result.put("total", cases.size());
        result.put("passed", passed);
        result.put("cases", details);
        return result;
    }

    public Map<String, Object> runAsync() {
        return runAsync(null);
    }

    public Map<String, Object> runAsync(String requestedEngine) {
        String engine = normalizeEngine(requestedEngine, defaultEngine);
        List<Map<String, Object>> cases = enabledCases();
        String runId = createRun(cases);
        String requestId = RequestContext.current();
        try {
            evalExecutor.execute(() -> {
                RequestContext.set(requestId);
                try {
                    List<Map<String, Object>> details = evaluateCases(cases, engine);
                    finishRun(runId, cases.size(), passedCount(details), details);
                } catch (RuntimeException ex) {
                    LOG.error("评测任务执行失败 runId={}", runId, ex);
                    try {
                        finishRun(runId, cases.size(), 0,
                                List.of(failureDetail("error", "评测执行失败：" + messageOf(ex))));
                    } catch (RuntimeException ignored) {
                        // The run row stays unfinished for a later retry.
                    }
                } finally {
                    RequestContext.clear();
                }
            });
        } catch (TaskRejectedException ex) {
            finishRun(runId, cases.size(), 0, List.of(failureDetail("rejected", "评测任务较多，请稍后再试")));
            throw new IllegalStateException("评测任务较多，请稍后再试");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", runId);
        result.put("engine", engine);
        result.put("total", cases.size());
        result.put("passed", 0);
        result.put("running", true);
        return result;
    }

    /**
     * 离线对比两个引擎：同一批启用用例、同一模型与会话上下文，返回逐用例结果与通过/终态/SQL 一致率。
     * 不写 rs_ask_eval_run，避免把两组结果混成一条无法解释的历史记录。
     */
    public Map<String, Object> compare(String requestedEngineA, String requestedEngineB) {
        String engineA = normalizeEngine(requestedEngineA, defaultEngine);
        String engineB = normalizeEngine(requestedEngineB, defaultEngine);
        if (engineA.equals(engineB)) {
            throw new IllegalArgumentException("对比的两个引擎不能相同");
        }
        return compareCases(enabledCases(), engineA, engineB);
    }

    Map<String, Object> compareCases(List<Map<String, Object>> cases, String engineA, String engineB) {
        List<Map<String, Object>> details = new ArrayList<>();
        int passedA = 0;
        int passedB = 0;
        int bothPassed = 0;
        int sameKind = 0;
        int sameMetric = 0;
        int sameSql = 0;
        for (Map<String, Object> item : cases) {
            Map<String, Object> left = evaluate(item, engineA);
            Map<String, Object> right = evaluate(item, engineB);
            boolean passA = Boolean.TRUE.equals(left.get("passed"));
            boolean passB = Boolean.TRUE.equals(right.get("passed"));
            if (passA) {
                passedA++;
            }
            if (passB) {
                passedB++;
            }
            if (passA && passB) {
                bothPassed++;
            }
            boolean kindSame = Objects.equals(left.get("kind"), right.get("kind"));
            boolean metricSame = Objects.equals(left.get("metricId"), right.get("metricId"));
            boolean sqlSame = Objects.equals(normalizeSql(left.get("sql")), normalizeSql(right.get("sql")));
            if (kindSame) {
                sameKind++;
            }
            if (metricSame) {
                sameMetric++;
            }
            if (sqlSame) {
                sameSql++;
            }
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("id", item.get("id"));
            detail.put("question", item.get("question"));
            detail.put("expectMetricId", item.get("expectMetricId"));
            detail.put("sameKind", kindSame);
            detail.put("sameMetricId", metricSame);
            detail.put("sameSql", sqlSame);
            detail.put(engineA, left);
            detail.put(engineB, right);
            details.add(detail);
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("engineA", engineA);
        summary.put("engineB", engineB);
        summary.put("total", cases.size());
        summary.put("passedA", passedA);
        summary.put("passedB", passedB);
        summary.put("bothPassed", bothPassed);
        summary.put("sameKind", sameKind);
        summary.put("sameMetricId", sameMetric);
        summary.put("sameSql", sameSql);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("summary", summary);
        result.put("cases", details);
        return result;
    }

    private List<Map<String, Object>> enabledCases() {
        return listCases().stream()
                .filter(item -> Boolean.TRUE.equals(item.get("enabled")))
                .toList();
    }

    private String createRun(List<Map<String, Object>> cases) {
        String runId = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        jdbc.update("INSERT INTO rs_ask_eval_run (id, total, passed) VALUES (?, ?, 0)", runId, cases.size());
        return runId;
    }

    private List<Map<String, Object>> evaluateCases(List<Map<String, Object>> cases, String engine) {
        List<Map<String, Object>> details = new ArrayList<>();
        for (Map<String, Object> item : cases) {
            details.add(evaluate(item, engine));
        }
        return details;
    }

    private static int passedCount(List<Map<String, Object>> details) {
        int passed = 0;
        for (Map<String, Object> detail : details) {
            if (Boolean.TRUE.equals(detail.get("passed"))) {
                passed += 1;
            }
        }
        return passed;
    }

    private void finishRun(String runId, int total, int passed, List<Map<String, Object>> details) {
        jdbc.update("""
                UPDATE rs_ask_eval_run
                SET finished_at = CURRENT_TIMESTAMP, total = ?, passed = ?, detail_json = ?
                WHERE id = ?
                """, total, passed, writeJson(details), runId);
    }

    private static Map<String, Object> failureDetail(String id, String reason) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("id", id);
        detail.put("question", "");
        detail.put("passed", false);
        detail.put("reason", reason);
        return detail;
    }

    private static String messageOf(Throwable ex) {
        return ex.getMessage() == null || ex.getMessage().isBlank() ? ex.getClass().getSimpleName() : ex.getMessage();
    }

    private Map<String, Object> evaluate(Map<String, Object> item, String requestedEngine) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("id", item.get("id"));
        detail.put("question", item.get("question"));
        detail.put("expectMetricId", item.get("expectMetricId"));
        try {
            String question = String.valueOf(item.get("question"));
            String engine = normalizeEngine(requestedEngine, defaultEngine);
            detail.put("engine", engine);
            Map<String, Object> answer;
            String runtime;
            if ("java".equals(engine)) {
                try {
                    answer = askWithJava(question, item.get("id"));
                    runtime = answer.get("runtime") == null
                            ? "java-agent" : String.valueOf(answer.get("runtime"));
                } catch (RuntimeException ex) {
                    detail.put("engineError", messageOf(ex));
                    answer = askData.askPublished(question);
                    runtime = "java-fallback";
                }
            } else {
                if (agent.enabled()) {
                    try {
                        answer = agent.ask(question, null);
                        runtime = "deep-agents";
                    } catch (AskAgentClient.AgentCallException ex) {
                        detail.put("agentErrorCode", ex.errorCode());
                        detail.put("agentRetryable", ex.retryable());
                        if (!ex.requestId().isBlank()) {
                            detail.put("agentRequestId", ex.requestId());
                        }
                        answer = askData.askPublished(question);
                        runtime = "java-fallback";
                    } catch (RuntimeException ex) {
                        detail.put("agentError", ex.getMessage() == null ? "问数 Agent 调用失败" : ex.getMessage());
                        answer = askData.askPublished(question);
                        runtime = "java-fallback";
                    }
                } else {
                    answer = askData.askPublished(question);
                    runtime = "java";
                }
            }
            detail.put("runtime", runtime);
            detail.put("kind", answer.get("kind"));
            detail.put("needsClarification", answer.get("needsClarification"));
            detail.put("needsSqlConfirm", answer.get("needsSqlConfirm"));
            String sql = answer.get("sql") == null ? "" : String.valueOf(answer.get("sql"));
            detail.put("sql", sql);
            boolean sqlSafe = true;
            if (!sql.isBlank()) {
                try {
                    SqlGuard.validateForAsk(sql);
                } catch (IllegalArgumentException ex) {
                    sqlSafe = false;
                    detail.put("sqlError", ex.getMessage());
                }
            }
            detail.put("sqlSafe", sqlSafe);
            String metricId = answer.get("metricId") == null ? "" : String.valueOf(answer.get("metricId"));
            boolean matched = Boolean.TRUE.equals(answer.get("matched"));
            boolean certified = Boolean.TRUE.equals(answer.get("certified"));
            String expect = item.get("expectMetricId") == null ? "" : String.valueOf(item.get("expectMetricId"));
            String expectKind = item.get("expectKind") == null ? "" : String.valueOf(item.get("expectKind")).trim();
            detail.put("expectKind", expectKind);
            String kind = answer.get("kind") == null ? "" : String.valueOf(answer.get("kind"));
            boolean ok;
            if (!expectKind.isBlank()) {
                ok = matchesExpectKind(expectKind, kind) && sqlSafe
                        && (expect.isBlank() || expect.equals(metricId));
            } else {
                ok = matched && expect.equals(metricId) && sqlSafe;
            }
            detail.put("passed", ok);
            detail.put("matched", matched);
            detail.put("certified", certified);
            detail.put("metricId", metricId);
            detail.put("period", answer.get("period"));
            detail.put("queryId", answer.get("queryId"));
            if (answer.get("toolErrors") != null) {
                detail.put("toolErrors", answer.get("toolErrors"));
            }
            if (answer.get("previewId") != null) {
                detail.put("previewId", answer.get("previewId"));
            }
            if (!ok) {
                if (!expectKind.isBlank()) {
                    detail.put("reason", "期望 kind " + expectKind + "，实际 " + kind);
                } else {
                    detail.put("reason", "期望指标 " + expect + "，实际 "
                            + (metricId.isBlank() ? "未命中" : metricId));
                }
            }
        } catch (RuntimeException ex) {
            detail.put("passed", false);
            detail.put("reason", ex.getMessage() == null ? "查询失败" : ex.getMessage());
        }
        return detail;
    }

    private Map<String, Object> askWithJava(String question, Object caseId) {
        if (javaAgent == null || !javaAgent.enabled()) {
            throw new IllegalStateException("Java 问数引擎未启用：LLM 未配置");
        }
        AskQueryContext.clear();
        try {
            String q = question == null ? "" : question.trim();
            AskConversationService.Prepared prepared = new AskConversationService.Prepared(
                    "eval-" + caseId,
                    q,
                    q,
                    null,
                    List.of(),
                    null,
                    null,
                    null,
                    null,
                    null
            );
            return javaAgent.ask(prepared, stage -> {
            });
        } finally {
            AskQueryContext.clear();
        }
    }

    static String normalizeEngine(String requested, String fallback) {
        String value = requested == null ? "" : requested.trim().toLowerCase(Locale.ROOT);
        if (value.isBlank()) {
            value = fallback == null ? "" : fallback.trim().toLowerCase(Locale.ROOT);
        }
        if (value.isBlank()) {
            value = "python";
        }
        if (!"python".equals(value) && !"java".equals(value)) {
            throw new IllegalArgumentException("engine 只能是 python 或 java");
        }
        return value;
    }

    private static String normalizeConfiguredEngine(String value) {
        return normalizeEngine(value, "python");
    }

    private static String normalizeSql(Object value) {
        if (value == null) {
            return "";
        }
        return String.valueOf(value).trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private void seedIfEmpty() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM rs_ask_eval_case", Integer.class);
        if (count != null && count > 0) {
            return;
        }
        SemanticCatalog catalog = askData.lockedCatalog(null);
        int index = 1;
        for (SemanticCatalog.Metric metric : catalog.metrics()) {
            List<String> samples = metric.sampleQuestions();
            if (samples == null || samples.isEmpty()) {
                continue;
            }
            String question = samples.get(0);
            if (question == null || question.isBlank()) {
                continue;
            }
            String id = "case-" + index;
            jdbc.update(
                    "INSERT INTO rs_ask_eval_case (id, question, expect_metric_id, enabled) VALUES (?, ?, ?, TRUE)",
                    id,
                    question.length() > 200 ? question.substring(0, 200) : question,
                    metric.id()
            );
            index += 1;
        }
    }

    /**
     * 非指标类迁移用例：按已确认的本地基线固定期望 kind，覆盖探索 SQL、澄清和能力问答。
     * 使用固定 id + ON CONFLICT DO NOTHING，重复启动/已被人工修改的用例不会被覆盖。
     */
    private void seedKindCasesIfMissing() {
        seedKindCase("kind-exploratory-1", "BOM 有多少条？", "exploratory");
        seedKindCase("kind-clarification-1", "欠料情况怎么样？",
                "clarification|not_found|general");
        seedKindCase("kind-capability-1", "你能做什么？", "capability");
    }

    private void seedKindCase(String id, String question, String expectKind) {
        jdbc.update("""
                INSERT INTO rs_ask_eval_case (id, question, expect_metric_id, expect_kind, enabled)
                VALUES (?, ?, NULL, ?, TRUE)
                ON CONFLICT (id) DO NOTHING
                """, id, question, expectKind);
    }

    static boolean matchesExpectKind(String expectKind, String actualKind) {
        if (expectKind == null || expectKind.isBlank()) {
            return false;
        }
        String actual = actualKind == null ? "" : actualKind.trim();
        for (String allowed : expectKind.split("\\|")) {
            if (allowed.trim().equals(actual)) {
                return true;
            }
        }
        return false;
    }

    private String writeJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception ex) {
            return "[]";
        }
    }

    private Object readJson(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return mapper.readValue(json, new TypeReference<List<Map<String, Object>>>() {
            });
        } catch (Exception ex) {
            return List.of();
        }
    }
}
