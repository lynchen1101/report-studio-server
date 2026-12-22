package com.reportstudio.ask;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.reportstudio.crypto.PasswordCipher;
import com.reportstudio.model.Datasource;
import com.reportstudio.query.QueryResult;
import com.reportstudio.query.QueryService;
import com.reportstudio.repo.DatasourceRepository;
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

    public AskDataService(SemanticCatalog catalog,
                          AskIntentParser parser,
                          MetricQueryCompiler compiler,
                          QueryService queryService,
                          DatasourceRepository datasources,
                          PasswordCipher cipher,
                          LlmClient llm,
                          ObjectMapper mapper) {
        this.catalog = catalog;
        this.parser = parser;
        this.compiler = compiler;
        this.queryService = queryService;
        this.datasources = datasources;
        this.cipher = cipher;
        this.llm = llm;
        this.mapper = mapper;
    }

    public Map<String, Object> catalog() {
        return catalog.overview();
    }

    public Map<String, Object> ask(String question) {
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("请输入业务问题");
        }
        String queryId = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        AskIntent intent = parser.parse(question);
        if (intent.metricId() == null && llm.enabled()) {
            intent = refineWithLlm(intent);
        }
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("queryId", queryId);
        answer.put("question", question.trim());
        answer.put("askedAt", Instant.now().toString());
        answer.put("llmEnabled", llm.enabled());
        if (intent.metricId() == null) {
            List<SemanticCatalog.Metric> suggestions = catalog.search(question);
            answer.put("matched", false);
            answer.put("conclusion", "这个问题还没有对上已建设的指标口径。请换一种问法，或从右侧指标中选择。");
            answer.put("suggestions", suggestions.stream().limit(6).map(this::metricCard).toList());
            answer.put("sampleQuestions", catalog.metrics().stream()
                    .flatMap(metric -> metric.sampleQuestions().stream())
                    .limit(8)
                    .toList());
            return answer;
        }
        SemanticCatalog.Metric metric = catalog.require(intent.metricId());
        String period = resolvePeriod(metric, intent);
        CompiledQuery compiled = compiler.compile(intent, period);
        QueryResult result = execute(compiled, compiled.needsCompute() ? 80000 : 2000);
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
        if (llm.enabled()) {
            String rewritten = llm.complete(
                    "你是 Report Studio 问数助手。只能根据给定口径和查询结果作答，不要编造数字。用简洁中文先给结论，再说明口径限制。",
                    "问题：" + question + "\n口径：" + metric.formula() + "\n期次：" + period
                            + "\n结果：" + safeJson(rows)
            );
            if (rewritten != null && !rewritten.isBlank()) {
                conclusion = rewritten.trim();
            }
        }
        answer.put("matched", true);
        answer.put("metric", metricCard(metric));
        answer.put("intent", intent);
        answer.put("period", period);
        answer.put("tenantId", catalog.defaultTenant());
        answer.put("conclusion", conclusion);
        answer.put("formula", metric.formula());
        answer.put("caveats", compiled.caveats());
        answer.put("sql", compiled.sql().trim());
        answer.put("params", compiled.params());
        answer.put("columns", columns);
        answer.put("rows", rows);
        answer.put("rowCount", rows.size());
        answer.put("truncated", result.truncated());
        answer.put("certified", metric.certified());
        return answer;
    }

    private AskIntent refineWithLlm(AskIntent intent) {
        String catalogText = catalog.metrics().stream()
                .map(metric -> metric.id() + " " + metric.title() + " " + String.join("/", metric.aliases()))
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

    private String resolvePeriod(SemanticCatalog.Metric metric, AskIntent intent) {
        if (intent.period() != null && !intent.period().isBlank()) {
            return intent.period();
        }
        String sql = compiler.latestPeriodSql(metric.id());
        if (sql == null) {
            return null;
        }
        QueryResult result = execute(new CompiledQuery(sql, Map.of(), List.of(), "period", false), 5);
        if (result.rows().isEmpty() || result.rows().get(0).get("period") == null) {
            return null;
        }
        return String.valueOf(result.rows().get(0).get("period"));
    }

    private QueryResult execute(CompiledQuery compiled, int rowLimit) {
        Datasource source = datasources.findById(catalog.defaultDatasourceId())
                .orElseThrow(() -> new IllegalArgumentException("默认数据源不存在"));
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
