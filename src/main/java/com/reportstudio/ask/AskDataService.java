package com.reportstudio.ask;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.reportstudio.crypto.PasswordCipher;
import com.reportstudio.model.Datasource;
import com.reportstudio.query.QueryResult;
import com.reportstudio.query.QueryService;
import com.reportstudio.repo.DatasourceRepository;
import com.reportstudio.sql.SqlGuard;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class AskDataService {
    private final SemanticCatalog catalog;
    private final AskIntentParser parser;
    private final MetricQueryCompiler compiler;
    private final QueryService queryService;
    private final DatasourceRepository datasources;
    private final PasswordCipher cipher;
    private final LlmClient llm;
    private final ObjectMapper mapper;
    private final SemanticAdminService semanticAdmin;
    private final AskExploreService explore;

    public AskDataService(SemanticCatalog catalog,
                          AskIntentParser parser,
                          MetricQueryCompiler compiler,
                          QueryService queryService,
                          DatasourceRepository datasources,
                          PasswordCipher cipher,
                          LlmClient llm,
                          ObjectMapper mapper,
                          @Lazy SemanticAdminService semanticAdmin,
                          @Lazy AskExploreService explore) {
        this.catalog = catalog;
        this.parser = parser;
        this.compiler = compiler;
        this.queryService = queryService;
        this.datasources = datasources;
        this.cipher = cipher;
        this.llm = llm;
        this.mapper = mapper;
        this.semanticAdmin = semanticAdmin;
        this.explore = explore;
    }

    public Map<String, Object> catalog() {
        Map<String, Object> overview = catalog.overview();
        overview.put("semanticVersion", catalog.version());
        overview.put("defaultDatasourceId", catalog.defaultDatasourceId());
        return overview;
    }

    public Map<String, Object> ask(String question) {
        return ask(question, null);
    }

    public Map<String, Object> ask(String question, String semanticVersion) {
        return ask(question, semanticVersion, null);
    }

    public Map<String, Object> ask(String question, String semanticVersion, String forceMetricId) {
        if (semanticVersion == null || semanticVersion.isBlank() || semanticVersion.equals(catalog.version())) {
            return run(catalog, parser, compiler, question, true, true, forceMetricId);
        }
        SemanticCatalog view = lockedCatalog(semanticVersion);
        return run(view, new AskIntentParser(view), new MetricQueryCompiler(view), question, true, true, forceMetricId);
    }

    public Map<String, Object> askPublished(String question) {
        return run(catalog, parser, compiler, question, true, false, null);
    }

    public SemanticCatalog lockedCatalog(String semanticVersion) {
        if (semanticVersion == null || semanticVersion.isBlank() || semanticVersion.equals(catalog.version())) {
            return catalog;
        }
        return semanticAdmin.catalogFor(semanticVersion);
    }

    public Map<String, Object> compilePublished(String question, String metricId, String semanticVersion) {
        SemanticCatalog view = lockedCatalog(semanticVersion);
        Map<String, Object> compiled = compileQuestion(view, question, metricId);
        compiled.put("semanticVersion", view.version());
        return compiled;
    }

    public Map<String, Object> queryPublished(String question, String metricId, String semanticVersion) {
        SemanticCatalog view = lockedCatalog(semanticVersion);
        Map<String, Object> preview = previewQuestion(view, question, metricId);
        preview.put("semanticVersion", view.version());
        return preview;
    }

    public Map<String, Object> compileQuestion(SemanticCatalog view, String question) {
        return compileQuestion(view, question, null);
    }

    public Map<String, Object> compileQuestion(SemanticCatalog view, String question, String forceMetricId) {
        return run(view, new AskIntentParser(view), new MetricQueryCompiler(view), question, false, false, forceMetricId);
    }

    public Map<String, Object> previewQuestion(SemanticCatalog view, String question) {
        return previewQuestion(view, question, null);
    }

    public Map<String, Object> previewQuestion(SemanticCatalog view, String question, String forceMetricId) {
        return run(view, new AskIntentParser(view), new MetricQueryCompiler(view), question, true, false, forceMetricId);
    }

    private Map<String, Object> run(SemanticCatalog view,
                                    AskIntentParser intentParser,
                                    MetricQueryCompiler queryCompiler,
                                    String question,
                                    boolean execute,
                                    boolean allowLlm) {
        return run(view, intentParser, queryCompiler, question, execute, allowLlm, null);
    }

    private Map<String, Object> run(SemanticCatalog view,
                                    AskIntentParser intentParser,
                                    MetricQueryCompiler queryCompiler,
                                    String question,
                                    boolean execute,
                                    boolean allowLlm,
                                    String forceMetricId) {
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("请输入业务问题");
        }
        String queryId = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        AskIntent intent = intentParser.parse(question);
        if (forceMetricId != null && !forceMetricId.isBlank()) {
            view.require(forceMetricId);
            intent = new AskIntent(intent.question(), forceMetricId, intent.period(), intent.latestPeriod(),
                    intent.figureCode(), intent.organizationCode(), intent.groupBy(), intent.topN(),
                    intent.startDate(), intent.endDate(), intent.measureHint());
        } else if (intent.metricId() == null && allowLlm && llm.enabled()) {
            intent = refineWithLlm(intent);
        }
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("queryId", queryId);
        answer.put("question", question.trim());
        answer.put("askedAt", Instant.now().toString());
        answer.put("llmEnabled", llm.enabled());
        answer.put("semanticVersion", view.version());
        if (intent.metricId() == null) {
            if (allowLlm && llm.enabled()) {
                if (isCapabilityQuestion(question)) {
                    return capabilityAnswer(view, answer, question);
                }
                try {
                    Map<String, Object> explored = explore.answer(question, view.version());
                    if (explored != null) {
                        explored.put("llmEnabled", true);
                        return explored;
                    }
                } catch (RuntimeException ignored) {
                    // 探索查询失败时改为引导确认。
                }
                return explore.guide(question, view.version());
            }
            answer.put("matched", false);
            answer.put("kind", AnswerKind.UNRESOLVED.value());
            answer.put("explorationAvailable", llm.enabled());
            answer.put("needsExploration", true);
            answer.put("conclusion", "未命中已发布指标。请继续检索元数据；仍不能确定统计对象、分子分母、时间或图表维度时，需要向用户确认。");
            answer.put("suggestions", view.search(question).stream().limit(6).map(this::metricCard).toList());
            return answer;
        }
        SemanticCatalog.Metric metric = view.require(intent.metricId());
        String period = resolvePeriod(view, queryCompiler, metric, intent);
        CompiledQuery compiled = queryCompiler.compile(intent, period);
        SqlGuard.validate(compiled.sql());
        answer.put("matched", true);
        answer.put("kind", AnswerKind.CERTIFIED.value());
        answer.put("metricId", metric.id());
        answer.put("exampleId", view.exampleId(metric.id(), question));
        answer.put("metric", metricCard(metric));
        answer.put("intent", intent);
        answer.put("semanticQuery", semanticQuery(intent, metric.id(), view.exampleId(metric.id(), question)));
        answer.put("period", period);
        answer.put("tenantId", AskQueryContext.tenant(view.defaultTenant()));
        answer.put("datasourceId", AskQueryContext.datasource(view.defaultDatasourceId()));
        answer.put("formula", metric.formula());
        answer.put("caveats", compiled.caveats());
        answer.put("sql", compiled.sql().trim());
        answer.put("params", compiled.params());
        answer.put("certified", metric.certified());
        answer.put("compileStrategy", metric.compileStrategy());
        if (!execute) {
            answer.put("conclusion", metric.title() + "已按当前口径编译 SQL。");
            return answer;
        }
        QueryResult result = execute(view, compiled, compiled.needsCompute() ? 80000 : 2000);
        List<Map<String, Object>> rows = result.rows();
        List<String> columns = result.columns();
        if (compiled.needsCompute()) {
            if ("plan_wave_rate".equals(metric.id())) {
                rows = WaveRateCalculator.compute(result.rows(), intent.organizationCode());
            } else if ("demand_fulfill_rate".equals(metric.id())) {
                rows = DemandFulfillCalculator.compute(result.rows(), intent.organizationCode(), intent.startDate());
            }
            columns = rows.isEmpty() ? List.of() : new ArrayList<>(rows.get(0).keySet());
        }
        String conclusion = conclude(metric, intent, period, rows);
        if (allowLlm && llm.enabled()) {
            String rewritten = llm.complete(
                    "你是 Report Studio 问数助手。只能根据给定口径和查询结果作答，不要编造数字。用简洁中文先给结论，再说明口径限制。",
                    "问题：" + question + "\n口径：" + metric.formula() + "\n期次：" + period
                            + "\n结果：" + safeJson(rows)
            );
            if (rewritten != null && !rewritten.isBlank()) {
                conclusion = rewritten.trim();
            }
        }
        answer.put("conclusion", conclusion);
        answer.put("columns", columns);
        answer.put("rows", rows);
        answer.put("rowCount", rows.size());
        answer.put("truncated", result.truncated());
        return answer;
    }

    private AskIntent refineWithLlm(AskIntent intent) {
        String catalogText = catalog.metrics().stream()
                .map(metric -> metric.id() + " " + metric.title() + " " + String.join("/", catalog.metricAliases(metric.id())))
                .reduce((a, b) -> a + "\n" + b)
                .orElse("");
        String content = llm.complete(
                "把用户问题映射到一个指标 id。只输出 JSON：{\"metricId\":\"...\"}。无法判断时 metricId 为空字符串。",
                "指标清单：\n" + catalogText + "\n问题：" + intent.question()
        );
        if (content == null) {
            return intent;
        }
        try {
            String json = content.substring(content.indexOf('{'), content.lastIndexOf('}') + 1);
            String metricId = mapper.readTree(json).path("metricId").asText("");
            if (metricId.isBlank()) {
                return intent;
            }
            catalog.require(metricId);
            return new AskIntent(intent.question(), metricId, intent.period(), intent.latestPeriod(),
                    intent.figureCode(), intent.organizationCode(), intent.groupBy(), intent.topN(),
                    intent.startDate(), intent.endDate(), intent.measureHint());
        } catch (Exception ex) {
            return intent;
        }
    }

    private String resolvePeriod(SemanticCatalog view, MetricQueryCompiler queryCompiler,
                                 SemanticCatalog.Metric metric, AskIntent intent) {
        if (intent.period() != null && !intent.period().isBlank()) {
            return intent.period();
        }
        if (!intent.latestPeriod()) {
            return null;
        }
        String sql = queryCompiler.latestPeriodSql(metric.id());
        if (sql == null) {
            return null;
        }
        QueryResult result = execute(view, new CompiledQuery(sql, Map.of(), List.of(), "period", false), 5);
        if (result.rows().isEmpty() || result.rows().get(0).get("period") == null) {
            return null;
        }
        return String.valueOf(result.rows().get(0).get("period"));
    }

    private QueryResult execute(SemanticCatalog view, CompiledQuery compiled, int rowLimit) {
        Datasource source = datasources.findById(AskQueryContext.datasource(view.defaultDatasourceId()))
                .orElseThrow(() -> new IllegalArgumentException("数据源不存在"));
        return queryService.query(
                source.jdbcUrl(),
                source.username(),
                cipher.decrypt(source.passwordEnc()),
                source.driverClass(),
                compiled.sql(),
                compiled.params(),
                rowLimit
        );
    }

    private String conclude(SemanticCatalog.Metric metric, AskIntent intent, String period, List<Map<String, Object>> rows) {
        if (rows == null || rows.isEmpty()) {
            return metric.title() + "在当前条件下没有返回数据。请检查期次、日期范围或组织过滤。";
        }
        Map<String, Object> first = rows.get(0);
        Map<String, Object> overall = overallRow(rows);
        String unit = metric.unit();
        boolean overallMarked = "整体".equals(String.valueOf(overall.get("period")));
        Object rate = overallMarked
                ? firstNonNull(overall, "accuracy_rate", "release_rate", "achieve_rate", "wave_rate", "fulfill_rate", "balance_rate")
                : null;
        if (rate == null && rows.size() == 1) {
            rate = firstNonNull(first, "accuracy_rate", "release_rate", "achieve_rate", "wave_rate", "fulfill_rate", "balance_rate");
        }
        if (rate == null && asksSingleValue(intent)) {
            rate = overallRate(rows);
        }
        if (rate != null) {
            return metric.title() + "为 " + rate + unit + periodText(period) + "。";
        }
        Object listedRate = firstNonNull(rows.get(rows.size() - 1), "accuracy_rate", "release_rate", "achieve_rate", "wave_rate", "fulfill_rate");
        if (listedRate != null) {
            return metric.title() + "共返回 " + rows.size() + " 行，最新结果为 " + listedRate + unit + periodText(period) + "。详见下表。";
        }
        Object qty = firstNonNull(overall, "w1", "unrestricted_quantity", "available_quantity", "required_quantity",
                "urgent_qty", "line_count", "order_count");
        if (qty != null && rows.size() == 1) {
            return metric.title() + "为 " + qty + unit + periodText(period) + "。";
        }
        return metric.title() + "已按认证口径查出 " + rows.size() + " 行" + periodText(period) + "。详见下表。";
    }

    private static boolean asksSingleValue(AskIntent intent) {
        String q = intent.question() == null ? "" : intent.question();
        return q.contains("多少") || q.contains("怎么样") || q.contains("如何");
    }

    private static Map<String, Object> overallRow(List<Map<String, Object>> rows) {
        for (Map<String, Object> row : rows) {
            Object dim = row.get("period");
            if (dim != null && "整体".equals(String.valueOf(dim))) {
                return row;
            }
        }
        return rows.get(0);
    }

    private static Object overallRate(List<Map<String, Object>> rows) {
        Double actual = sum(rows, "actual_qty", "direct_cnt", "equal_mrp_total", "release_pr_cnt");
        Double plan = sum(rows, "plan_qty", "total_cnt", "total_pr_cnt", "denom_qty");
        if (actual == null || plan == null || plan == 0) {
            return null;
        }
        return Math.round(actual * 10000.0 / plan) / 100.0;
    }

    private static Double sum(List<Map<String, Object>> rows, String... keys) {
        double total = 0;
        boolean found = false;
        for (Map<String, Object> row : rows) {
            Object value = firstNonNull(row, keys);
            if (value instanceof Number number) {
                total += number.doubleValue();
                found = true;
            } else if (value != null) {
                try {
                    total += Double.parseDouble(String.valueOf(value));
                    found = true;
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
        }
        return found ? total : null;
    }

    private boolean isCapabilityQuestion(String question) {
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

    private Map<String, Object> capabilityAnswer(SemanticCatalog view, Map<String, Object> answer, String question) {
        List<SemanticCatalog.Metric> metrics = view.metrics();
        String titles = metrics.stream().limit(8).map(SemanticCatalog.Metric::title).reduce((a, b) -> a + "、" + b).orElse("已发布指标");
        answer.put("matched", false);
        answer.put("certified", false);
        answer.put("kind", AnswerKind.CAPABILITY.value());
        answer.put("llmEnabled", true);
        answer.put("conclusion", "我可以回答两类问题。一类是已发布指标，例如" + titles
                + "。另一类是语义层尚未覆盖的问题，我会按数据源元数据生成只读 SQL 做探索性查询。"
                + "你可以直接问「本期物料计划准确率是多少？」，也可以问「BOM 有多少条？」。当前问题是：「" + question.trim() + "」。");
        answer.put("suggestions", metrics.stream().limit(6).map(this::metricCard).toList());
        answer.put("sampleQuestions", metrics.stream()
                .flatMap(metric -> metric.sampleQuestions().stream())
                .limit(8)
                .toList());
        return answer;
    }

    private Map<String, Object> metricCard(SemanticCatalog.Metric metric) {
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("id", metric.id());
        card.put("title", metric.title());
        card.put("domain", metric.domain());
        card.put("certified", metric.certified());
        card.put("formula", metric.formula());
        card.put("reportName", metric.reportName());
        card.put("table", metric.schema() + "." + metric.table());
        card.put("sampleQuestions", metric.sampleQuestions());
        return card;
    }

    private Map<String, Object> semanticQuery(AskIntent intent, String metricId, String exampleId) {
        Map<String, Object> query = new LinkedHashMap<>();
        query.put("question", intent.question());
        query.put("metric", metricId);
        Map<String, Object> time = new LinkedHashMap<>();
        if (intent.period() != null && !intent.period().isBlank()) {
            time.put("type", "named_period");
            time.put("value", intent.period());
        } else if (intent.latestPeriod()) {
            time.put("type", "current_period");
        } else {
            time.put("type", "date_range");
            time.put("start", intent.startDate());
            time.put("end", intent.endDate());
        }
        query.put("time", time);
        query.put("dimensions", intent.groupBy() == null ? List.of() : List.of(intent.groupBy()));
        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("organization_code", intent.organizationCode());
        filters.put("figure_code", intent.figureCode());
        query.put("filters", filters);
        query.put("topN", intent.topN());
        query.put("exampleId", exampleId);
        return query;
    }

    private String safeJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception ex) {
            return String.valueOf(value);
        }
    }

    private static Object firstNonNull(Map<String, Object> row, String... keys) {
        for (String key : keys) {
            if (row.get(key) != null) {
                return row.get(key);
            }
        }
        return null;
    }

    private static String periodText(String period) {
        return period == null || period.isBlank() ? "" : "，期次 " + period;
    }
}
