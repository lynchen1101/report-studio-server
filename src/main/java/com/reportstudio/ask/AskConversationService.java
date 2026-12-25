package com.reportstudio.ask;

import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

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
    private final AskDataService askData;
    private final AskExploreService explore;
    private final AskAgentClient agent;
    private final AskHistoryService history;
    private final AskDocumentService documents;

    public AskConversationService(AskDataService askData,
                                  @Lazy AskExploreService explore,
                                  AskAgentClient agent,
                                  AskHistoryService history,
                                  AskDocumentService documents) {
        this.askData = askData;
        this.explore = explore;
        this.agent = agent;
        this.history = history;
        this.documents = documents;
    }

    public Map<String, Object> answer(AskTurn turn) {
        return answer(turn, stage -> {
        });
    }

    public Map<String, Object> answer(AskTurn turn, Consumer<Map<String, String>> stages) {
        if (turn == null || turn.question() == null || turn.question().isBlank()) {
            throw new IllegalArgumentException("请输入业务问题");
        }
        AskQueryContext.apply(turn.datasourceId(), turn.tenantId());
        try {
            return answerInContext(turn, stages);
        } finally {
            AskQueryContext.clear();
        }
    }

    private Map<String, Object> answerInContext(AskTurn turn, Consumer<Map<String, String>> stages) {
        if (Boolean.TRUE.equals(turn.confirmSql()) && turn.sql() != null && !turn.sql().isBlank()) {
            stages.accept(stage("query", "正在执行已确认的探索 SQL"));
            Prepared prepared = prepare(turn);
            Map<String, Object> confirmed = explore.confirm(prepared.originalQuestion(), turn.sql(), prepared.semanticVersion());
            documents.attach(confirmed, prepared.originalQuestion());
            confirmed.put("conversationId", prepared.conversationId());
            confirmed.put("resolvedQuestion", prepared.question());
            return persist(turn, prepared, confirmed);
        }
        stages.accept(stage("match", "正在匹配已发布口径"));
        Prepared prepared = prepare(turn);
        if (prepared.clarification() != null) {
            stages.accept(stage("clarify", "需要先确认查询对象"));
            return persist(turn, prepared, prepared.clarification());
        }
        if (prepared.selectedMetricId() == null) {
            Map<String, Object> documented = documents.answerIfMatched(prepared.originalQuestion(), prepared.semanticVersion());
            if (documented != null) {
                stages.accept(stage("docs", "正在检索文档知识"));
                documented.put("conversationId", prepared.conversationId());
                documented.put("resolvedQuestion", prepared.question());
                return persist(turn, prepared, documented);
            }
        }
        stages.accept(stage("link", "正在检索元数据和字段"));
        Map<String, Object> answer;
        if (agent.enabled() && useAgent(prepared)) {
            try {
                stages.accept(stage("query", "正在查询"));
                answer = agent.ask(prepared);
            } catch (RuntimeException ignored) {
                stages.accept(stage("query", "正在按已发布语义查询"));
                answer = javaAsk(prepared);
            }
        } else {
            stages.accept(stage("query", useAgent(prepared) ? "正在查询" : "正在按元数据探索查询"));
            answer = javaAsk(prepared);
        }
        answer = recoverUnmatched(prepared, answer, stages);
        answer = coerceSqlConfirm(prepared, answer);
        if (Boolean.TRUE.equals(answer.get("needsSqlConfirm"))) {
            stages.accept(stage("confirm", "请确认探索 SQL 后再执行"));
        }
        documents.attach(answer, prepared.originalQuestion());
        answer.put("conversationId", prepared.conversationId());
        answer.put("resolvedQuestion", prepared.question());
        if (prepared.selectedTable() != null) {
            answer.put("selectedTable", prepared.selectedTable());
        }
        return persist(turn, prepared, answer);
    }

    private Map<String, Object> persist(AskTurn turn, Prepared prepared, Map<String, Object> answer) {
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

    private Map<String, Object> recoverUnmatched(Prepared prepared, Map<String, Object> answer,
                                                 Consumer<Map<String, String>> stages) {
        if (!needsMoreExploration(answer)) {
            return answer;
        }
        stages.accept(stage("explore", "正在按元数据探索查询"));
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
        stages.accept(stage("clarify", "需要确认统计对象和口径"));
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
                || Boolean.TRUE.equals(answer.get("fromDocuments"))) {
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
        if (answer == null || Boolean.TRUE.equals(answer.get("needsClarification"))) {
            return false;
        }
        if (Boolean.TRUE.equals(answer.get("needsSqlConfirm"))) {
            return false;
        }
        if (Boolean.TRUE.equals(answer.get("fromDocuments"))) {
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

    Prepared prepare(AskTurn turn) {
        String conversationId = turn.conversationId() == null || turn.conversationId().isBlank()
                ? UUID.randomUUID().toString().replace("-", "").substring(0, 16)
                : turn.conversationId().trim();
        String original = turn.question().trim();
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
        if (selectedMetric == null && selectedTable == null && !isCapabilityQuestion(original) && !isFollowUp(original, turn.history())) {
            Map<String, Object> clarification = detectClarification(original, rewritten, catalog, conversationId);
            if (clarification != null) {
                return new Prepared(conversationId, original, rewritten, turn.semanticVersion(), turn.history(),
                        null, null, clarification, turn.datasourceId(), turn.tenantId());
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

    private boolean useAgent(Prepared prepared) {
        if (prepared.selectedTable() != null) {
            return false;
        }
        if (prepared.selectedMetricId() != null || isCapabilityQuestion(prepared.originalQuestion())) {
            return true;
        }
        if (isFollowUp(prepared.originalQuestion(), prepared.history())) {
            AskHistoryItem last = lastAssistant(prepared.history());
            return last != null && last.metricId() != null && !last.metricId().isBlank();
        }
        SemanticCatalog catalog = askData.lockedCatalog(prepared.semanticVersion());
        int best = 0;
        for (SemanticCatalog.Metric metric : catalog.metrics()) {
            best = Math.max(best, catalog.score(metric, prepared.question()));
        }
        return best >= 40;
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

    private static String tableSubtitle(Map<String, Object> table) {
        String comment = table.get("comment") == null ? "" : String.valueOf(table.get("comment"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> columns = (List<Map<String, Object>>) table.getOrDefault("matchedColumns", List.of());
        if (!columns.isEmpty()) {
            String fields = columns.stream()
                    .limit(3)
                    .map(item -> String.valueOf(item.get("name")))
                    .reduce((a, b) -> a + "、" + b)
                    .orElse("");
            return (comment.isBlank() ? "匹配字段 " : comment + " · ") + fields;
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
            String sql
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
