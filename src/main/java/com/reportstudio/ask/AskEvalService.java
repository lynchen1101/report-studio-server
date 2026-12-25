package com.reportstudio.ask;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class AskEvalService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final AskDataService askData;

    public AskEvalService(JdbcTemplate jdbc, ObjectMapper mapper, AskDataService askData) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.askData = askData;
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
        List<Map<String, Object>> cases = listCases().stream()
                .filter(item -> Boolean.TRUE.equals(item.get("enabled")))
                .toList();
        String runId = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        jdbc.update("INSERT INTO rs_ask_eval_run (id, total, passed) VALUES (?, ?, 0)", runId, cases.size());
        List<Map<String, Object>> details = new ArrayList<>();
        int passed = 0;
        for (Map<String, Object> item : cases) {
            Map<String, Object> detail = evaluate(item);
            details.add(detail);
            if (Boolean.TRUE.equals(detail.get("passed"))) {
                passed += 1;
            }
        }
        jdbc.update("""
                UPDATE rs_ask_eval_run
                SET finished_at = CURRENT_TIMESTAMP, total = ?, passed = ?, detail_json = ?
                WHERE id = ?
                """, cases.size(), passed, writeJson(details), runId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", runId);
        result.put("total", cases.size());
        result.put("passed", passed);
        result.put("cases", details);
        return result;
    }

    private Map<String, Object> evaluate(Map<String, Object> item) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("id", item.get("id"));
        detail.put("question", item.get("question"));
        detail.put("expectMetricId", item.get("expectMetricId"));
        try {
            Map<String, Object> answer = askData.askPublished(String.valueOf(item.get("question")));
            String metricId = answer.get("metricId") == null ? "" : String.valueOf(answer.get("metricId"));
            boolean matched = Boolean.TRUE.equals(answer.get("matched"));
            boolean certified = Boolean.TRUE.equals(answer.get("certified"));
            String expect = item.get("expectMetricId") == null ? "" : String.valueOf(item.get("expectMetricId"));
            boolean ok = matched && expect.equals(metricId);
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
