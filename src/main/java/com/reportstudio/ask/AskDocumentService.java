package com.reportstudio.ask;

import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@Service
public class AskDocumentService {
    private final JdbcTemplate jdbc;
    private final AskRetrieveService retrieve;

    public AskDocumentService(JdbcTemplate jdbc, @Lazy AskRetrieveService retrieve) {
        this.jdbc = jdbc;
        this.retrieve = retrieve;
    }

    public List<Map<String, Object>> list() {
        return jdbc.query("""
                SELECT id, title, tags, content, enabled, created_at, updated_at
                FROM rs_ask_document
                ORDER BY updated_at DESC
                """, (rs, index) -> row(rs.getString("id"), rs.getString("title"), rs.getString("tags"),
                rs.getString("content"), rs.getBoolean("enabled"),
                String.valueOf(rs.getTimestamp("created_at")), String.valueOf(rs.getTimestamp("updated_at"))));
    }

    public Map<String, Object> get(String id) {
        List<Map<String, Object>> rows = jdbc.query("""
                SELECT id, title, tags, content, enabled, created_at, updated_at
                FROM rs_ask_document WHERE id = ?
                """, (rs, index) -> row(rs.getString("id"), rs.getString("title"), rs.getString("tags"),
                rs.getString("content"), rs.getBoolean("enabled"),
                String.valueOf(rs.getTimestamp("created_at")), String.valueOf(rs.getTimestamp("updated_at"))), id);
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("文档不存在");
        }
        return rows.get(0);
    }

    public Map<String, Object> save(Map<String, Object> request) {
        String title = text(request == null ? null : request.get("title"));
        String content = text(request == null ? null : request.get("content"));
        String tags = text(request == null ? null : request.get("tags"));
        if (title.isBlank() || content.isBlank()) {
            throw new IllegalArgumentException("文档标题和正文不能为空");
        }
        boolean enabled = request == null || request.get("enabled") == null || Boolean.parseBoolean(String.valueOf(request.get("enabled")));
        String id = text(request == null ? null : request.get("id"));
        if (id.isBlank()) {
            id = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            jdbc.update("""
                    INSERT INTO rs_ask_document (id, title, tags, content, enabled)
                    VALUES (?, ?, ?, ?, ?)
                    """, id, title, tags, content, enabled);
        } else {
            int updated = jdbc.update("""
                    UPDATE rs_ask_document
                    SET title = ?, tags = ?, content = ?, enabled = ?, updated_at = CURRENT_TIMESTAMP
                    WHERE id = ?
                    """, title, tags, content, enabled, id);
            if (updated == 0) {
                throw new IllegalArgumentException("文档不存在");
            }
        }
        retrieve.refreshDocuments();
        return get(id);
    }

    public void delete(String id) {
        jdbc.update("DELETE FROM rs_ask_document WHERE id = ?", id);
        retrieve.refreshDocuments();
    }

    public List<Map<String, Object>> search(String question) {
        List<String> keys = AskExploreService.keywordsOf(question);
        if (question != null && !question.isBlank()) {
            keys = new ArrayList<>(keys);
            String compact = question.replaceAll("[？?。，,！!；;：:\\s]", "");
            if (compact.length() >= 2 && compact.length() <= 20 && !keys.contains(compact)) {
                keys.add(compact);
            }
        }
        if (keys.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> docs = list().stream().filter(item -> Boolean.TRUE.equals(item.get("enabled"))).toList();
        List<Map<String, Object>> hits = new ArrayList<>();
        for (Map<String, Object> doc : docs) {
            int score = score(doc, question, keys);
            score = Math.max(score, (int) Math.round(AskRetrieveService.trigramSimilarity(
                    question == null ? "" : question,
                    doc.get("title") + " " + doc.get("tags") + " " + doc.get("content")) * 40));
            if (score <= 0) {
                continue;
            }
            Map<String, Object> hit = new LinkedHashMap<>(doc);
            hit.put("score", score);
            hit.put("snippet", snippet(String.valueOf(doc.get("content")), keys));
            hits.add(hit);
        }
        hits.sort((a, b) -> Integer.compare((Integer) b.get("score"), (Integer) a.get("score")));
        return hits.size() > 5 ? new ArrayList<>(hits.subList(0, 5)) : hits;
    }

    public Map<String, Object> answerIfMatched(String question, String semanticVersion) {
        if (!isDefinitionQuestion(question)) {
            return null;
        }
        List<Map<String, Object>> hits = search(question);
        if (hits.isEmpty() || ((Number) hits.get(0).get("score")).intValue() < 20) {
            return null;
        }
        return answer(question, semanticVersion, hits);
    }

    public void attach(Map<String, Object> answer, String question) {
        if (answer == null) {
            return;
        }
        List<Map<String, Object>> hits = search(question);
        if (!hits.isEmpty()) {
            answer.put("relatedDocuments", hits.stream().map(this::card).toList());
        }
    }

    public Map<String, Object> answer(String question, String semanticVersion, List<Map<String, Object>> hits) {
        StringBuilder text = new StringBuilder("根据文档知识：\n\n");
        int topScore = hits.isEmpty() ? 0 : ((Number) hits.get(0).getOrDefault("score", 0)).intValue();
        int minimumScore = Math.max(20, topScore / 2);
        for (Map<String, Object> hit : hits.stream()
                .filter(item -> ((Number) item.getOrDefault("score", 0)).intValue() >= minimumScore)
                .limit(3)
                .toList()) {
            text.append("**").append(hit.get("title")).append("**\n");
            text.append(hit.get("content")).append("\n\n");
        }
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("queryId", "");
        answer.put("question", question);
        answer.put("askedAt", Instant.now().toString());
        answer.put("matched", true);
        answer.put("certified", false);
        answer.put("kind", AnswerKind.GENERAL.value());
        answer.put("fromDocuments", true);
        answer.put("semanticVersion", semanticVersion);
        answer.put("conclusion", text.toString().trim());
        answer.put("relatedDocuments", hits.stream().map(this::card).toList());
        answer.put("caveats", List.of("这是文档知识回答，没有执行数据查询。"));
        return answer;
    }

    static boolean isDefinitionQuestion(String question) {
        String text = question == null ? "" : question.replace("？", "").replace("?", "").trim();
        return text.contains("是什么")
                || text.contains("什么是")
                || text.contains("定义")
                || text.contains("怎么算")
                || text.contains("怎么计算")
                || text.contains("如何计算")
                || text.contains("如何算")
                || text.contains("怎么统计")
                || text.contains("如何统计")
                || text.contains("计算公式")
                || text.contains("计算逻辑")
                || text.contains("取数逻辑")
                || text.contains("怎么取数")
                || text.contains("口径说明")
                || text.contains("文档");
    }

    private Map<String, Object> card(Map<String, Object> doc) {
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("id", doc.get("id"));
        card.put("title", doc.get("title"));
        card.put("tags", doc.get("tags"));
        card.put("snippet", doc.get("snippet"));
        return card;
    }

    private static int score(Map<String, Object> doc, String question, List<String> keys) {
        String title = String.valueOf(doc.getOrDefault("title", "")).toLowerCase(Locale.ROOT);
        String tags = String.valueOf(doc.getOrDefault("tags", "")).toLowerCase(Locale.ROOT);
        String content = String.valueOf(doc.getOrDefault("content", "")).toLowerCase(Locale.ROOT);
        String q = question == null ? "" : question.toLowerCase(Locale.ROOT);
        int score = 0;
        if (!title.isBlank() && q.contains(title)) {
            score += 50;
        }
        for (String key : keys) {
            String token = key.toLowerCase(Locale.ROOT);
            if (title.contains(token)) {
                score += 24;
            }
            if (tags.contains(token)) {
                score += 16;
            }
            if (content.contains(token)) {
                score += 10;
            }
        }
        return score;
    }

    private static String snippet(String content, List<String> keys) {
        if (content == null) {
            return "";
        }
        String text = content.replace('\n', ' ').trim();
        for (String key : keys) {
            int index = text.toLowerCase(Locale.ROOT).indexOf(key.toLowerCase(Locale.ROOT));
            if (index >= 0) {
                int start = Math.max(0, index - 20);
                int end = Math.min(text.length(), index + 80);
                return (start > 0 ? "…" : "") + text.substring(start, end) + (end < text.length() ? "…" : "");
            }
        }
        return text.length() > 80 ? text.substring(0, 80) + "…" : text;
    }

    private static Map<String, Object> row(String id, String title, String tags, String content, boolean enabled,
                                           String createdAt, String updatedAt) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("title", title);
        row.put("tags", tags);
        row.put("content", content);
        row.put("enabled", enabled);
        row.put("createdAt", createdAt);
        row.put("updatedAt", updatedAt);
        return row;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }
}
