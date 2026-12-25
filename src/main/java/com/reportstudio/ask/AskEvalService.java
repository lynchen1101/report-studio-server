package com.reportstudio.ask;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.reportstudio.observability.RequestContext;
import com.reportstudio.sql.SqlGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class AskEvalService {
    private static final Logger LOG = LoggerFactory.getLogger(AskEvalService.class);

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final AskDataService askData;
    private final AskAgentClient agent;
    private final ThreadPoolTaskExecutor evalExecutor;

    public AskEvalService(JdbcTemplate jdbc, ObjectMapper mapper, AskDataService askData, AskAgentClient agent,
                          @Qualifier("askEvalExecutor") ThreadPoolTaskExecutor evalExecutor) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.askData = askData;
        this.agent = agent;
        this.evalExecutor = evalExecutor;
    }

    public List<Map<String, Object>> listCases() {
        seedIfEmpty();
        return jdbc.query("""
                SELECT id, question, expect_metric_id, enabled
                FROM rs_ask_eval_case
                ORDER BY id
                """, (rs, index) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getString("id"));
            row.put("question", rs.getString("question"));
            row.put("expectMetricId", rs.getString("expect_metric_id"));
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
        List<Map<String, Object>> cases = enabledCases();
        String runId = createRun(cases);
        List<Map<String, Object>> details = evaluateCases(cases);
        int passed = passedCount(details);
        finishRun(runId, cases.size(), passed, details);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", runId);
        result.put("total", cases.size());
        result.put("passed", passed);
        result.put("cases", details);
        return result;
    }

    public Map<String, Object> runAsync() {
        List<Map<String, Object>> cases = enabledCases();
        String runId = createRun(cases);
        String requestId = RequestContext.current();
        try {
            evalExecutor.execute(() -> {
                RequestContext.set(requestId);
                try {
                    List<Map<String, Object>> details = evaluateCases(cases);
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
        result.put("total", cases.size());
        result.put("passed", 0);
        result.put("running", true);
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

    private List<Map<String, Object>> evaluateCases(List<Map<String, Object>> cases) {
        List<Map<String, Object>> details = new ArrayList<>();
        for (Map<String, Object> item : cases) {
            details.add(evaluate(item));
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

    private Map<String, Object> evaluate(Map<String, Object> item) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("id", item.get("id"));
        detail.put("question", item.get("question"));
        detail.put("expectMetricId", item.get("expectMetricId"));
        try {
            String question = String.valueOf(item.get("question"));
            Map<String, Object> answer;
            String runtime;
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
            detail.put("runtime", runtime);
            detail.put("kind", answer.get("kind"));
            detail.put("needsClarification", answer.get("needsClarification"));
            detail.put("needsSqlConfirm", answer.get("needsSqlConfirm"));
            String sql = answer.get("sql") == null ? "" : String.valueOf(answer.get("sql"));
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
            boolean ok = matched && expect.equals(metricId) && sqlSafe;
            detail.put("passed", ok);
            detail.put("matched", matched);
            detail.put("certified", certified);
            detail.put("metricId", metricId);
            detail.put("period", answer.get("period"));
            detail.put("queryId", answer.get("queryId"));
            if (!ok) {
                detail.put("reason", "期望指标 " + expect + "，实际 "
                        + (metricId.isBlank() ? "未命中" : metricId));
            }
        } catch (RuntimeException ex) {
            detail.put("passed", false);
            detail.put("reason", ex.getMessage() == null ? "查询失败" : ex.getMessage());
        }
        return detail;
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
