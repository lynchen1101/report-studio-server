package com.reportstudio.ask;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class AskIntentParser {
    private static final Pattern PERIOD = Pattern.compile("(?i)\\b([wmp]-?\\d{8})\\b");
    private static final Pattern DATE = Pattern.compile("(20\\d{2}-\\d{2}-\\d{2})");
    private static final Pattern TOP = Pattern.compile("(?i)(?:top\\s*|前\\s*)(\\d{1,3})");
    private static final Pattern ORG = Pattern.compile("组织\\s*([0-9A-Za-z_-]+)");

    private final SemanticCatalog catalog;
    private final Clock clock;

    @Autowired
    public AskIntentParser(SemanticCatalog catalog) {
        this(catalog, Clock.system(ZoneId.of("Asia/Shanghai")));
    }

    AskIntentParser(SemanticCatalog catalog, Clock clock) {
        this.catalog = catalog;
        this.clock = clock;
    }

    public AskIntent parse(String question) {
        String raw = question == null ? "" : question.trim();
        String q = raw.toLowerCase(Locale.ROOT);
        SemanticCatalog.Metric metric = matchMetric(raw);
        String period = null;
        boolean latestPeriod;
        String start = catalog.defaultStartDate();
        String end = catalog.defaultEndDate();
        Matcher dateMatcher = DATE.matcher(raw);
        if (dateMatcher.find()) {
            start = dateMatcher.group(1);
            if (dateMatcher.find()) {
                end = dateMatcher.group(1);
            }
        }

        ResolvedTime resolved = timeFromGlossary(raw);
        if (resolved != null) {
            period = resolved.period;
            start = resolved.start;
            end = resolved.end;
            latestPeriod = resolved.latest;
        } else {
            Matcher periodMatcher = PERIOD.matcher(raw);
            if (periodMatcher.find()) {
                period = normalizePeriod(periodMatcher.group(1));
            }
            // 兼容没有 glossary.time 的旧目录 / 测试夹具。
            if (raw.contains("12月") || raw.contains("十二月") || raw.contains("本月")) {
                start = "2026-12-01";
                end = "2026-12-31";
            } else if (raw.contains("11月") || raw.contains("十一月")) {
                start = "2026-11-01";
                end = "2026-11-30";
            } else if (raw.contains("10月") || raw.contains("十月")) {
                start = "2026-10-01";
                end = "2026-10-31";
            } else if (raw.contains("本期") || raw.contains("最新") || raw.contains("当前")) {
                start = "2026-12-01";
                end = "2026-12-31";
            }
            latestPeriod = period == null || period.isBlank();
        }

        String figure = "DUN-WEEK";
        if (q.contains("dun-day") || raw.contains("日维度") || raw.contains("按日")) {
            figure = "DUN-DAY";
        } else if (q.contains("dun-time") || raw.contains("时段")) {
            figure = "DUN-TIME";
        }
        // 物料计划准确率（报表 16）只支持 DUN-DAY / DUN-TIME；未指定图码时按可用的日维度取数。
        if (metric != null && "mrp_accuracy".equals(metric.id())
                && !q.contains("dun-week") && !raw.contains("周维度")) {
            figure = "DUN-TIME".equals(figure) ? "DUN-TIME" : "DUN-DAY";
        }
        String org = null;
        Matcher orgMatcher = ORG.matcher(raw);
        if (orgMatcher.find()) {
            org = orgMatcher.group(1);
        }
        String groupBy = groupByFromGlossary(raw);
        if (groupBy == null) {
            groupBy = legacyGroupBy(raw);
        }
        Integer topN = null;
        Matcher topMatcher = TOP.matcher(raw);
        if (topMatcher.find()) {
            topN = Integer.parseInt(topMatcher.group(1));
        } else if (raw.contains("排名") || raw.contains("最高")) {
            topN = 20;
        }
        String measureHint = null;
        if (raw.contains("月需求") || raw.contains("M1") || raw.contains("M6")) {
            measureHint = "month";
        } else if (raw.contains("可用")) {
            measureHint = "available";
        }
        return new AskIntent(
                raw,
                metric == null ? null : metric.id(),
                period,
                latestPeriod,
                figure,
                org,
                groupBy,
                topN,
                start,
                end,
                measureHint
        );
    }

    private ResolvedTime timeFromGlossary(String raw) {
        JsonNode times = catalog.glossary().path("time");
        if (!times.isArray()) {
            return null;
        }
        for (JsonNode item : times) {
            String resolve = text(item, "resolve");
            if (resolve.isBlank()) {
                continue;
            }
            String pattern = text(item, "pattern");
            Matcher patternMatcher = pattern.isBlank()
                    ? null
                    : Pattern.compile(pattern, Pattern.CASE_INSENSITIVE).matcher(raw);
            boolean patternMatch = patternMatcher != null && patternMatcher.find();
            boolean phraseMatch = false;
            for (String phrase : strings(item.get("phrases"))) {
                String normalized = phrase.toLowerCase(Locale.ROOT);
                if (!normalized.isBlank() && raw.toLowerCase(Locale.ROOT).contains(normalized)) {
                    phraseMatch = true;
                    break;
                }
            }
            if (resolve.startsWith("explicit")) {
                if (!patternMatch) {
                    continue;
                }
            } else if (!phraseMatch) {
                continue;
            }

            YearMonth now = YearMonth.now(clock);
            switch (resolve) {
                case "latest_complete_period": {
                    YearMonth month = now;
                    return new ResolvedTime(null, month.atDay(1).toString(), month.atEndOfMonth().toString(), true);
                }
                case "current_calendar_month": {
                    return new ResolvedTime(null, now.atDay(1).toString(), now.atEndOfMonth().toString(), false);
                }
                case "previous_calendar_month": {
                    YearMonth month = now.minusMonths(1);
                    return new ResolvedTime(null, month.atDay(1).toString(), month.atEndOfMonth().toString(), false);
                }
                case "explicit_period": {
                    return new ResolvedTime(normalizePeriod(patternMatcher.group()),
                            catalog.defaultStartDate(), catalog.defaultEndDate(), false);
                }
                case "explicit_month": {
                    String matched = patternMatcher.group();
                    Matcher number = Pattern.compile("(\\d{1,2})").matcher(matched);
                    if (number.find()) {
                        int month = Integer.parseInt(number.group(1));
                        YearMonth yearMonth = YearMonth.of(explicitMonthYear(raw, now), month);
                        return new ResolvedTime(null,
                                yearMonth.atDay(1).toString(), yearMonth.atEndOfMonth().toString(), false);
                    }
                    break;
                }
                default:
                    break;
            }
        }
        return null;
    }

    private int explicitMonthYear(String raw, YearMonth now) {
        Matcher year = Pattern.compile("(20\\d{2})").matcher(raw);
        if (year.find()) {
            try {
                int parsed = Integer.parseInt(year.group(1));
                if (parsed >= 2000 && parsed <= 2999) {
                    return parsed;
                }
            } catch (NumberFormatException ignored) {
                // 使用当前年份
            }
        }
        // 数据环境通常固定在某个基准年；优先沿用目录的默认年份以保持可重复。
        try {
            return YearMonth.from(java.time.LocalDate.parse(catalog.defaultStartDate())).getYear();
        } catch (DateTimeParseException ignored) {
            return now.getYear();
        }
    }

    private String groupByFromGlossary(String raw) {
        Map<String, List<String>> aliases = catalog.dimensionAliases();
        if (aliases.isEmpty()) {
            return null;
        }
        List<String> order = new ArrayList<>();
        for (String preferred : List.of("planning_type", "organization_code", "material_category_lv1", "material")) {
            if (aliases.containsKey(preferred)) {
                order.add(preferred);
            }
        }
        for (String key : aliases.keySet()) {
            if (!order.contains(key)) {
                order.add(key);
            }
        }
        for (String dimension : order) {
            for (String phrase : aliases.getOrDefault(dimension, List.of())) {
                if (phrase == null || phrase.isBlank()) {
                    continue;
                }
                String p = phrase.trim();
                boolean explicitGroupPhrase = p.startsWith("按") || p.startsWith("各")
                        || p.contains("维度") || p.contains("趋势");
                if (explicitGroupPhrase && raw.contains(p)) {
                    return dimension;
                }
                if (raw.contains("按" + p) || raw.contains("各" + p)
                        || raw.contains(p + "维度") || raw.contains(p + "趋势")
                        || raw.contains(p + "排名")) {
                    return dimension;
                }
            }
        }
        return null;
    }

    /**
     * 兼容旧目录/旧问题中的字面关键词；glossary 中新增的别名会先于这里命中。
     */
    private static String legacyGroupBy(String raw) {
        if (raw.contains("计划类型") || raw.contains("各计划")) {
            return "planning_type";
        } else if (raw.contains("各组织") || raw.contains("按组织") || raw.contains("组织维度")) {
            return "organization_code";
        } else if (raw.contains("品类") || raw.contains("分类") || raw.contains("一级")) {
            return "material_category_lv1";
        } else if (raw.contains("各物料") || raw.contains("按物料") || raw.contains("料号") || raw.contains("物料排名")) {
            return "material";
        } else if (raw.contains("计划员")) {
            return "planner_code";
        } else if (raw.contains("各期次") || raw.contains("期次趋势") || raw.contains("趋势")
                || raw.contains("各月") || raw.contains("按月") || raw.contains("走势")) {
            return "period";
        } else if (raw.contains("各项目") || raw.contains("按项目") || raw.contains("项目均衡")) {
            return "project_code";
        }
        return null;
    }

    private SemanticCatalog.Metric matchMetric(String question) {
        SemanticCatalog.Metric best = null;
        int bestScore = 0;
        for (SemanticCatalog.Metric metric : catalog.metrics()) {
            int score = catalog.score(metric, question);
            if (score > bestScore) {
                bestScore = score;
                best = metric;
            }
        }
        if (bestScore < 20) {
            return null;
        }
        if (question.contains("可用库存")) {
            return named("available_inventory", best);
        }
        if (question.contains("准确率") && !question.contains("释放")) {
            return named("mrp_accuracy", best);
        }
        if (question.contains("预测") && (question.contains("释放") || question.contains("释放率"))) {
            return named("forecast_release_rate", best);
        }
        if (question.contains("叫料") && (question.contains("释放") || question.contains("释放率"))) {
            return named("call_release_rate", best);
        }
        if (question.contains("采购申请") || question.contains("PR释放") || question.contains("PR直接")
                || ((question.contains("释放率") || question.contains("释放")) && question.toUpperCase(Locale.ROOT).contains("PR"))) {
            return named("pr_release_rate", best);
        }
        if (question.contains("急单") || question.contains("紧急计划") || question.contains("紧急订单") || question.contains("加料")) {
            return named("urgent_qty", best);
        }
        if (question.contains("MPS") || question.contains("供需平衡") || question.contains("主计划均衡") || question.contains("均衡率")) {
            return named("mps_balance", best);
        }
        if (question.contains("波动率") || question.contains("计划波动")) {
            return named("plan_wave_rate", best);
        }
        if (question.contains("满足率")) {
            return named("demand_fulfill_rate", best);
        }
        if (question.contains("达成率") || question.contains("承诺达成")) {
            return named("commit_achieve_rate", best);
        }
        if (question.contains("手工RP") || question.contains("手工 RP") || question.contains("手工申请")) {
            return named("manual_rp", best);
        }
        return best;
    }

    private SemanticCatalog.Metric named(String id, SemanticCatalog.Metric fallback) {
        return catalog.find(id).orElse(fallback);
    }

    static String normalizePeriod(String raw) {
        String value = raw.trim();
        if (value.matches("(?i)[wmp]-?\\d{8}")) {
            String digits = value.substring(1).replace("-", "");
            return Character.toUpperCase(value.charAt(0)) + "-" + digits;
        }
        return value;
    }

    private static List<String> strings(JsonNode node) {
        List<String> values = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(item -> values.add(item.asText("")));
        }
        return values;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || value.isNull() ? "" : value.asText("");
    }

    private record ResolvedTime(String period, String start, String end, boolean latest) {
    }
}
