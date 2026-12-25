package com.reportstudio.ask;

import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class AskIntentParser {
    private static final Pattern PERIOD = Pattern.compile("(?i)\\b([wm]-?\\d{8})\\b");
    private static final Pattern DATE = Pattern.compile("(20\\d{2}-\\d{2}-\\d{2})");
    private static final Pattern TOP = Pattern.compile("(?i)(?:top\\s*|前\\s*)(\\d{1,3})");
    private static final Pattern ORG = Pattern.compile("组织\\s*([0-9A-Za-z_-]+)");

    private final SemanticCatalog catalog;

    public AskIntentParser(SemanticCatalog catalog) {
        this.catalog = catalog;
    }

    public AskIntent parse(String question) {
        String raw = question == null ? "" : question.trim();
        String q = raw.toLowerCase(Locale.ROOT);
        SemanticCatalog.Metric metric = matchMetric(raw);
        String period = null;
        Matcher periodMatcher = PERIOD.matcher(raw);
        if (periodMatcher.find()) {
            period = normalizePeriod(periodMatcher.group(1));
        }
        boolean latest = period == null && (raw.contains("本期") || raw.contains("最新") || raw.contains("当前"));
        String figure = "DUN-WEEK";
        if (q.contains("dun-day") || raw.contains("日维度") || raw.contains("按日")) {
            figure = "DUN-DAY";
        } else if (q.contains("dun-time") || raw.contains("时段")) {
            figure = "DUN-TIME";
        }
        String org = null;
        Matcher orgMatcher = ORG.matcher(raw);
        if (orgMatcher.find()) {
            org = orgMatcher.group(1);
        }
        String groupBy = null;
        if (raw.contains("计划类型") || raw.contains("各计划")) {
            groupBy = "planning_type";
        } else if (raw.contains("各组织") || raw.contains("按组织") || raw.contains("组织维度")) {
            groupBy = "organization_code";
        } else if (raw.contains("品类") || raw.contains("分类") || raw.contains("一级")) {
            groupBy = "material_category_lv1";
        } else if (raw.contains("各物料") || raw.contains("按物料") || raw.contains("料号") || raw.contains("物料排名")) {
            groupBy = "material";
        } else if (raw.contains("计划员")) {
            groupBy = "planner_code";
        } else if (raw.contains("各期次") || raw.contains("期次趋势") || raw.contains("趋势") || raw.contains("各月") || raw.contains("按月") || raw.contains("走势")) {
            groupBy = "period";
        } else if (raw.contains("各项目") || raw.contains("按项目") || raw.contains("项目均衡")) {
            groupBy = "project_code";
        }
        Integer topN = null;
        Matcher topMatcher = TOP.matcher(raw);
        if (topMatcher.find()) {
            topN = Integer.parseInt(topMatcher.group(1));
        } else if (raw.contains("排名") || raw.contains("最高")) {
            topN = 20;
        }
        String start = catalog.defaultStartDate();
        String end = catalog.defaultEndDate();
        Matcher dateMatcher = DATE.matcher(raw);
        if (dateMatcher.find()) {
            start = dateMatcher.group(1);
            if (dateMatcher.find()) {
                end = dateMatcher.group(1);
            }
        }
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
                latest || period == null,
                figure,
                org,
                groupBy,
                topN,
                start,
                end,
                measureHint
        );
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
        if (value.matches("(?i)[wm]\\d{8}")) {
            return value.charAt(0) + "-" + value.substring(1);
        }
        return value;
    }
}
