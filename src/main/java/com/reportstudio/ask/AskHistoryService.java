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
public class AskHistoryService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public AskHistoryService(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public List<Map<String, Object>> listConversations() {
        return jdbc.query("""
                SELECT id, title, created_at, updated_at
                FROM rs_ask_conversation
                ORDER BY updated_at DESC
                LIMIT 50
                """, (rs, index) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getString("id"));
            row.put("title", rs.getString("title"));
            row.put("createdAt", String.valueOf(rs.getTimestamp("created_at")));
            row.put("updatedAt", String.valueOf(rs.getTimestamp("updated_at")));
            return row;
        });
    }

    public Map<String, Object> getConversation(String id) {
        List<Map<String, Object>> heads = jdbc.query("""
                SELECT id, title, created_at, updated_at
                FROM rs_ask_conversation
                WHERE id = ?
                """, (rs, index) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getString("id"));
            row.put("title", rs.getString("title"));
            row.put("createdAt", String.valueOf(rs.getTimestamp("created_at")));
            row.put("updatedAt", String.valueOf(rs.getTimestamp("updated_at")));
            return row;
        }, id);
        if (heads.isEmpty()) {
            throw new java.util.NoSuchElementException("会话不存在");
        }
        Map<String, Object> conversation = heads.get(0);
        conversation.put("messages", listMessages(id));
        return conversation;
    }

    public void deleteConversation(String id) {
        jdbc.update("DELETE FROM rs_ask_message WHERE conversation_id = ?", id);
        jdbc.update("DELETE FROM rs_ask_conversation WHERE id = ?", id);
    }

    public Map<String, Object> saveTurn(String conversationId, String userText, Map<String, Object> answer) {
        String title = userText == null || userText.isBlank() ? "未命名会话" : trimTitle(userText);
        Integer exists = jdbc.queryForObject(
                "SELECT COUNT(*) FROM rs_ask_conversation WHERE id = ?",
                Integer.class,
                conversationId
        );
        if (exists == null || exists == 0) {
            jdbc.update("INSERT INTO rs_ask_conversation (id, title) VALUES (?, ?)", conversationId, title);
        } else {
            jdbc.update("UPDATE rs_ask_conversation SET updated_at = CURRENT_TIMESTAMP WHERE id = ?", conversationId);
        }
        insertMessage(conversationId, "user", userText, null, null, null);
        String assistantId = insertMessage(
                conversationId,
                "assistant",
                String.valueOf(answer.getOrDefault("conclusion", "")),
                writeJson(answer),
                Boolean.TRUE.equals(answer.get("needsClarification")) || Boolean.TRUE.equals(answer.get("needsSqlConfirm"))
                        ? String.valueOf(answer.getOrDefault("question", userText))
                        : null,
                null
        );
        answer.put("assistantMessageId", assistantId);
        answer.put("conversationId", conversationId);
        return answer;
    }

    public Map<String, Object> saveFeedback(String messageId, String feedback, String note) {
        String value = feedback == null ? "" : feedback.trim().toLowerCase();
        if (!value.isBlank() && !"up".equals(value) && !"down".equals(value)) {
            throw new IllegalArgumentException("反馈只能是有用或无用");
        }
        int updated = jdbc.update(
                "UPDATE rs_ask_message SET feedback = ?, feedback_note = ? WHERE id = ? AND role = 'assistant'",
                value.isBlank() ? null : value,
                note,
                messageId
        );
        if (updated == 0) {
            throw new java.util.NoSuchElementException("回答不存在");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", messageId);
        result.put("feedback", value.isBlank() ? null : value);
        result.put("feedbackNote", note);
        return result;
    }

    public List<Map<String, Object>> listFavorites() {
        return jdbc.query("""
                SELECT id, question, created_at
                FROM rs_ask_favorite
                ORDER BY created_at DESC
                """, (rs, index) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getString("id"));
            row.put("question", rs.getString("question"));
            row.put("createdAt", String.valueOf(rs.getTimestamp("created_at")));
            return row;
        });
    }

    public Map<String, Object> addFavorite(String question) {
        String text = question == null ? "" : question.trim();
        if (text.isBlank()) {
            throw new IllegalArgumentException("请填写要收藏的问法");
        }
        if (text.length() > 200) {
            text = text.substring(0, 200);
        }
        List<Map<String, Object>> existing = jdbc.query(
                "SELECT id, question FROM rs_ask_favorite WHERE question = ?",
                (rs, index) -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", rs.getString("id"));
                    row.put("question", rs.getString("question"));
                    return row;
                },
                text
        );
        if (!existing.isEmpty()) {
            return existing.get(0);
        }
        String id = newId();
        jdbc.update("INSERT INTO rs_ask_favorite (id, question) VALUES (?, ?)", id, text);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("question", text);
        return row;
    }

    public void deleteFavorite(String id) {
        jdbc.update("DELETE FROM rs_ask_favorite WHERE id = ?", id);
    }

    private List<Map<String, Object>> listMessages(String conversationId) {
        return jdbc.query("""
                SELECT id, role, text, answer_json, pending_question, error, feedback, feedback_note, created_at
                FROM rs_ask_message
                WHERE conversation_id = ?
                ORDER BY created_at, id
                """, (rs, index) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getString("id"));
            row.put("role", rs.getString("role"));
            row.put("text", rs.getString("text"));
            row.put("pendingQuestion", rs.getString("pending_question"));
            row.put("error", rs.getString("error"));
            row.put("feedback", rs.getString("feedback"));
            row.put("feedbackNote", rs.getString("feedback_note"));
            row.put("createdAt", String.valueOf(rs.getTimestamp("created_at")));
            String json = rs.getString("answer_json");
            if (json != null && !json.isBlank()) {
                row.put("answer", readJson(json));
            }
            return row;
        }, conversationId);
    }

    private String insertMessage(String conversationId, String role, String text, String answerJson,
                                 String pendingQuestion, String error) {
        String id = newId();
        jdbc.update("""
                INSERT INTO rs_ask_message
                  (id, conversation_id, role, text, answer_json, pending_question, error)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, id, conversationId, role, text == null ? "" : text, answerJson, pendingQuestion, error);
        return id;
    }

    private String writeJson(Map<String, Object> answer) {
        try {
            return mapper.writeValueAsString(answer);
        } catch (Exception ex) {
            return "{}";
        }
    }

    private Map<String, Object> readJson(String json) {
        try {
            return mapper.readValue(json, new TypeReference<>() {
            });
        } catch (Exception ex) {
            return new LinkedHashMap<>();
        }
    }

    private static String trimTitle(String text) {
        String title = text.replace('\n', ' ').trim();
        return title.length() > 40 ? title.substring(0, 40) : title;
    }

    private static String newId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }
}
