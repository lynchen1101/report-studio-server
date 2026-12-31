package com.reportstudio.ask;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Component
public class MetricQueryCompiler {
    private static final String PR_EXCLUDED = """
            'zixiang.wu','xingxing.huang','xiaohua.ao','tommy.long','meixia.liu',
            'lily.xiong','johnny.huang','hunter.cheung','hongyi.fang','duke.chen'
            """;

    private final SemanticCatalog catalog;

    public MetricQueryCompiler(SemanticCatalog catalog) {
        this.catalog = catalog;
    }

    public CompiledQuery compile(AskIntent intent, String resolvedPeriod) {
        String metricId = intent.metricId();
        Map<String, String> params = new LinkedHashMap<>();
        params.put("tenant_id", AskQueryContext.tenant(catalog.defaultTenant()));
        params.put("period", resolvedPeriod);
        params.put("figure_code", intent.figureCode());
        params.put("organization_code", blankToNull(intent.organizationCode()));
        params.put("start_date", intent.startDate());
        params.put("end_date", intent.endDate());
        params.put("limit", String.valueOf(intent.topN() == null ? 50 : intent.topN()));
        List<String> caveats = new ArrayList<>();
        SemanticCatalog.Metric metric = catalog.require(metricId);
        caveats.add(metric.formula());
        if (!metric.certified()) {
            caveats.add("该指标尚未绑定认证报表，结果按探索性口径返回。");
        }
        if (metric.compileSql() != null && !metric.compileSql().isBlank()) {
            caveats.add("该指标按配置的 SQL 模板编译。");
            boolean compute = "sql_then_compute".equals(metric.compileStrategy());
            return new CompiledQuery(metric.compileSql(), params, caveats, "template", compute);
        }
        return switch (metricId) {
            case "planning_demand" -> planning(intent, params, caveats);
            case "mrp_accuracy" -> accuracy(intent, params, caveats);
            case "pr_release_rate" -> prRelease(intent, params, caveats);
            case "forecast_release_rate" -> forecast(intent, params, caveats);
            case "call_release_rate" -> callRelease(intent, params, caveats);
            case "urgent_qty" -> urgent(intent, params, caveats);
            case "plan_wave_rate" -> sourceFetch("wave", params, caveats);
            case "demand_fulfill_rate" -> {
                if (!mentionsExplicitMonth(intent)) {
                    params.put("start_date", "2026-12-01");
                    params.put("end_date", "2026-12-31");
                }
                yield sourceFetch("fulfill", params, caveats);
            }
            case "commit_achieve_rate" -> commit(intent, params, caveats);
            case "manual_rp" -> manualRp(intent, params, caveats);
            case "mps_balance" -> mpsBalance(intent, params, caveats);
            case "onhand_inventory" -> onhand(intent, params, caveats);
            case "available_inventory" -> available(intent, params, caveats);
            case "purchase_order" -> purchase(intent, params, caveats);
            case "sales_order" -> sales(intent, params, caveats);
            default -> throw new IllegalArgumentException("尚未实现指标编译：" + metricId);
        };
    }

    public String latestPeriodSql(String metricId) {
        SemanticCatalog.Metric metric = catalog.find(metricId).orElse(null);
        if (metric != null && metric.latestPeriodSql() != null && !metric.latestPeriodSql().isBlank()) {
            return metric.latestPeriodSql();
        }
        return switch (metricId) {
            case "planning_demand" -> """
                    select planning_period_code as period
                    from themetis_data.project_planning_summary_data
                    where workbench_code = 'PROJECT_PLANNING'
                    group by 1 order by 1 desc limit 1
                    """;
            case "mrp_accuracy" -> """
                    select planning_period_code as period
                    from themetis_data.mrp_business_jit_ok_rate
                    group by planning_period_code
                    having count(*) filter (where source_code = figure_code) > 0
                       and count(*) filter (where source_code = 'MRP_PLAN') > 0
                    order by planning_period_code desc
                    limit 1
                    """;
            case "pr_release_rate" -> "select max(planning_period_code) as period from themetis_data.mrp_business_pr_release_rate";
            case "forecast_release_rate" ->
                    "select max(planning_period_code) as period from themetis_data.jit_dun_demand_plan_qty_adj_detail";
            case "call_release_rate" ->
                    "select max(jit_period_code) as period from themetis_data.jit_dun_demand_plan_qty_adj_detail";
            case "commit_achieve_rate" ->
                    "select max(planning_period_code) as period from themetis_data.mrp_business_delivery_complete_rate";
            case "mps_balance" ->
                    "select max(planning_period_code) as period from themetis_data.mps_operation_balance_project";
            case "onhand_inventory" -> "select max(period_code) as period from themetis_data.stg_onhand_inventory";
            case "sales_order" -> "select max(period_code) as period from themetis_data.stg_sales_order";
            default -> null;
        };
    }

    private CompiledQuery planning(AskIntent intent, Map<String, String> params, List<String> caveats) {
        caveats.add("已剔除 demand_object 含合计、上期、调整前的行，避免重复计算。");
        caveats.add("W 桶与 M 桶不能相加。");
        boolean monthly = "month".equals(intent.measureHint()) || (intent.question() != null && intent.question().contains("月"));
        String measures = monthly
                ? "sum(bk_qty_010) as m1, sum(bk_qty_011) as m2, sum(bk_qty_012) as m3, sum(bk_qty_013) as m4, sum(bk_qty_014) as m5, sum(bk_qty_015) as m6"
                : "sum(bk_qty_001) as w1, sum(bk_qty_002) as w2, sum(bk_qty_003) as w3, sum(bk_qty_004) as w4, sum(bk_qty_005) as w5, sum(bk_qty_006) as w6, sum(bk_qty_007) as w7, sum(bk_qty_008) as w8, sum(bk_qty_009) as w9";
        String group = "planning_type".equals(intent.groupBy()) || intent.groupBy() == null
                ? "planning_type, demand_type"
                : safeGroup(intent.groupBy(), "planning_type, demand_type");
        String sql = """
                select %s, %s
                from themetis_data.project_planning_summary_data
                where workbench_code = 'PROJECT_PLANNING'
                  and tenant_id = cast(:tenant_id as bigint)
                  and lower(planning_period_code) = lower(:period)
                  and demand_object not like '%%合计%%'
                  and demand_object not like '%%上期%%'
                  and demand_object not like '%%调整前%%'
                group by %s
                order by 1, 2
                """.formatted(group, measures, group);
        return new CompiledQuery(sql, params, caveats, group, false);
    }

    private CompiledQuery accuracy(AskIntent intent, Map<String, String> params, List<String> caveats) {
        String figure = accuracyFigure(intent);
        params.put("figure_code", figure);
        caveats.add("图码 " + figure + "；物料计划准确率只支持 DUN-DAY / DUN-TIME。期次大小写不敏感。");
        caveats.add("仅有计划来源、没有实际来源的期次不作为完整准确率期次。");
        caveats.add("当前可计算准确率的完整期次料号为 MOCK 演示数据，结果按看板同一口径计算。");
        String dim = intent.groupBy();
        String select;
        String group;
        if ("material_category_lv1".equals(dim) || "material".equals(dim) || "organization_code".equals(dim)) {
            select = dim + " as dim,";
            group = " group by " + dim + " order by accuracy_rate desc nulls last";
        } else {
            select = "";
            group = "";
        }
        String sql = """
                select %s
                  round(100.0 * sum(case when source_code = figure_code then bucket_qty else 0 end)
                    / nullif(sum(case when source_code = 'MRP_PLAN' then bucket_qty else 0 end), 0), 2) as accuracy_rate,
                  sum(case when source_code = figure_code then bucket_qty else 0 end) as actual_qty,
                  sum(case when source_code = 'MRP_PLAN' then bucket_qty else 0 end) as plan_qty
                from themetis_data.mrp_business_jit_ok_rate
                where tenant_id = cast(:tenant_id as bigint)
                  and lower(btrim(planning_period_code)) = lower(btrim(:period))
                  and figure_code = :figure_code
                  and (cast(:organization_code as text) is null or btrim(cast(:organization_code as text)) = '' or btrim(organization_code) = btrim(cast(:organization_code as text)))
                %s
                """.formatted(select, group);
        return new CompiledQuery(sql, params, caveats, dim == null ? "total" : dim, false);
    }

    private static String accuracyFigure(AskIntent intent) {
        String requested = intent.figureCode() == null ? "" : intent.figureCode().trim().toUpperCase(Locale.ROOT);
        boolean explicitWeek = intent.question() != null
                && (intent.question().toLowerCase(Locale.ROOT).contains("dun-week")
                || intent.question().contains("周维度"));
        if (explicitWeek) {
            throw new IllegalArgumentException(
                    "物料计划准确率（mrp_accuracy）只支持 DUN-DAY 或 DUN-TIME 图码，不支持 DUN-WEEK。请改用 DUN-DAY 或 DUN-TIME。");
        }
        if ("DUN-TIME".equals(requested)) {
            return "DUN-TIME";
        }
        if ("DUN-DAY".equals(requested) || requested.isBlank() || "DUN-WEEK".equals(requested)) {
            // 解析器对未指定图码的问题默认给 DUN-WEEK；mrp_accuracy 不支持 DUN-WEEK，回落到可用的 DUN-DAY。
            return "DUN-DAY";
        }
        throw new IllegalArgumentException(
                "物料计划准确率（mrp_accuracy）只支持 DUN-DAY 或 DUN-TIME 图码，不支持 " + requested + "。");
    }

    private CompiledQuery prRelease(AskIntent intent, Map<String, String> params, List<String> caveats) {
        caveats.add("已按看板口径剔除指定计划员。");
        boolean currentSlice = currentSlice(intent);
        boolean byPeriod = !currentSlice && (intent.groupBy() == null || "period".equals(intent.groupBy()));
        String periodFilter = currentSlice
                ? "and lower(btrim(planning_period_code)) = lower(btrim(:period))"
                : """
                  and to_date(substring(lower(btrim(planning_period_code)) from '([0-9]{8})$'), 'YYYYMMDD')
                    between cast(:start_date as date) and cast(:end_date as date)
                  """;
        String sql = currentSlice ? """
                select btrim(planning_period_code) as period,
                  sum(coalesce(release_pr_cnt,0)) as release_pr_cnt,
                  sum(coalesce(total_pr_cnt,0)) as total_pr_cnt,
                  round(100.0 * sum(coalesce(release_pr_cnt,0)) / nullif(sum(coalesce(total_pr_cnt,0)),0), 1) as release_rate
                from themetis_data.mrp_business_pr_release_rate
                where tenant_id = cast(:tenant_id as bigint)
                  %s
                  and (cast(:organization_code as text) is null or btrim(cast(:organization_code as text)) = '' or btrim(organization_code) = btrim(cast(:organization_code as text)))
                  and lower(coalesce(planner_code,'')) not in (%s)
                group by 1
                """.formatted(periodFilter, PR_EXCLUDED) : byPeriod ? """
                select btrim(planning_period_code) as period,
                  sum(coalesce(release_pr_cnt,0)) as release_pr_cnt,
                  sum(coalesce(total_pr_cnt,0)) as total_pr_cnt,
                  round(100.0 * sum(coalesce(release_pr_cnt,0)) / nullif(sum(coalesce(total_pr_cnt,0)),0), 1) as release_rate
                from themetis_data.mrp_business_pr_release_rate
                where tenant_id = cast(:tenant_id as bigint)
                  and to_date(substring(lower(btrim(planning_period_code)) from '([0-9]{8})$'), 'YYYYMMDD')
                    between cast(:start_date as date) and cast(:end_date as date)
                  and (cast(:organization_code as text) is null or btrim(cast(:organization_code as text)) = '' or btrim(organization_code) = btrim(cast(:organization_code as text)))
                  and lower(coalesce(planner_code,'')) not in (%s)
                group by 1
                order by 1
                """.formatted(PR_EXCLUDED) : """
                select btrim(organization_code) as organization_code,
                  sum(coalesce(release_pr_cnt,0)) as release_pr_cnt,
                  sum(coalesce(total_pr_cnt,0)) as total_pr_cnt,
                  round(100.0 * sum(coalesce(release_pr_cnt,0)) / nullif(sum(coalesce(total_pr_cnt,0)),0), 1) as release_rate
                from themetis_data.mrp_business_pr_release_rate
                where tenant_id = cast(:tenant_id as bigint)
                  and to_date(substring(lower(btrim(planning_period_code)) from '([0-9]{8})$'), 'YYYYMMDD')
                    between cast(:start_date as date) and cast(:end_date as date)
                  and (cast(:organization_code as text) is null or btrim(cast(:organization_code as text)) = '' or btrim(organization_code) = btrim(cast(:organization_code as text)))
                  and lower(coalesce(planner_code,'')) not in (%s)
                group by 1
                order by release_rate desc nulls last
                """.formatted(PR_EXCLUDED);
        return new CompiledQuery(sql, params, caveats, currentSlice || byPeriod ? "period" : "organization_code", false);
    }

    private CompiledQuery forecast(AskIntent intent, Map<String, String> params, List<String> caveats) {
        String periodFilter = currentSlice(intent)
                ? "and lower(btrim(planning_period_code)) = lower(btrim(:period))"
                : """
                    and to_date(substring(lower(btrim(planning_period_code)) from '([0-9]{8})$'), 'YYYYMMDD')
                      between cast(:start_date as date) and cast(:end_date as date)
                  """;
        String sql = """
                with base as (
                  select btrim(planning_period_code) as planning_period_code,
                    btrim(material) as material,
                    case when coalesce(org_bucket_qty,0) = coalesce(adj_bucket_qty,0) then 1 else 0 end as bucket_direct
                  from themetis_data.jit_dun_demand_plan_qty_adj_detail
                  where tenant_id = cast(:tenant_id as bigint)
                    and btrim(coalesce(figure_code,'')) = 'DUN-WEEK'
                    and material is not null and btrim(material) <> ''
                    %s
                    and (cast(:organization_code as text) is null or btrim(cast(:organization_code as text)) = '' or btrim(organization_code) = btrim(cast(:organization_code as text)))
                ),
                mat as (
                  select planning_period_code, material,
                    case when min(bucket_direct) = 1 then 1 else 0 end as is_direct
                  from base
                  group by 1, 2
                )
                select planning_period_code as period,
                  count(*) as total_cnt,
                  sum(is_direct) as direct_cnt,
                  round(100.0 * sum(is_direct) / nullif(count(*),0), 2) as release_rate
                from mat
                group by 1
                order by 1
                """.formatted(periodFilter);
        return new CompiledQuery(sql, params, caveats, "period", false);
    }

    private CompiledQuery callRelease(AskIntent intent, Map<String, String> params, List<String> caveats) {
        String periodFilter = currentSlice(intent)
                ? """
                    and (
                      lower(btrim(jit_period_code)) = lower(btrim(:period))
                      or lower(btrim(planning_period_code)) = lower(btrim(:period))
                      or replace(lower(btrim(jit_period_code)), 'w-', '') = replace(replace(lower(btrim(:period)), 'p-', ''), 'w-', '')
                    )
                  """
                : """
                    and to_date(substring(lower(btrim(jit_period_code)) from '([0-9]{8})$'), 'YYYYMMDD')
                      between cast(:start_date as date) and cast(:end_date as date)
                  """;
        String sql = """
                select btrim(jit_period_code) as period,
                  sum(coalesce(equal_mrp_total,0)) as equal_mrp_total,
                  sum(coalesce(equal_mrp_total,0) + coalesce(no_equal_mrp_total,0)) as total_cnt,
                  round(100.0 * sum(coalesce(equal_mrp_total,0))
                    / nullif(sum(coalesce(equal_mrp_total,0) + coalesce(no_equal_mrp_total,0)),0), 2) as release_rate
                from themetis_data.jit_dun_demand_plan_qty_adj_detail
                where tenant_id = cast(:tenant_id as bigint)
                  and btrim(figure_code) = :figure_code
                  and jit_period_code is not null and btrim(jit_period_code) <> ''
                  %s
                  and (cast(:organization_code as text) is null or btrim(cast(:organization_code as text)) = '' or btrim(organization_code) = btrim(cast(:organization_code as text)))
                group by 1
                order by 1
                """.formatted(periodFilter);
        return new CompiledQuery(sql, params, caveats, "period", false);
    }

    private CompiledQuery urgent(AskIntent intent, Map<String, String> params, List<String> caveats) {
        String monthLabel = monthLabel(intent, params);
        params.put("month_label", monthLabel);
        // 与报表数据集 #10（mpo_urgent_qty）的 month_stat 口径保持一致：
        // 先按 pickupname 去重到“急单”，再按月统计急单数与计划员数。
        // 直接从 themetis_data.scp_jit_planning_details_current_out 计算，不再依赖
        // 不存在的预计算表 themetis_report.mpo_urgent_qty。
        String sql = """
                with params as (
                  select cast(:start_date as date) as start_d,
                    cast(:end_date as date) as end_d,
                    nullif(btrim(cast(:organization_code as text)), '') as org_code
                ),
                parsed as (
                  select btrim(pickupname) as pickupname,
                    to_date(left(btrim(createdate), 10), 'YYYY-MM-DD') as create_d,
                    coalesce(nullif(btrim(planusername), ''), '未指定计划员') as planner,
                    btrim(orgnum) as org_code
                  from themetis_data.scp_jit_planning_details_current_out
                  where pickupname is not null
                    and btrim(pickupname) <> ''
                    and createdate is not null
                    and btrim(createdate) <> ''
                    and left(btrim(createdate), 10) ~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}$'
                ),
                scoped as (
                  select distinct p.pickupname, p.create_d, p.planner, p.org_code
                  from parsed p
                  cross join params x
                  where p.create_d between x.start_d and x.end_d
                    and (x.org_code is null or p.org_code = x.org_code)
                ),
                month_stat as (
                  select to_char(create_d, 'FMMM') || '月' as bucket_key,
                    date_trunc('month', create_d)::date as month_start,
                    count(*)::numeric as metric_num,
                    count(distinct planner)::numeric as metric_num2
                  from scoped
                  group by 1, 2
                )
                select bucket_key as month, metric_num as urgent_qty, metric_num2 as related_count
                from month_stat
                where (cast(:month_label as text) is null or bucket_key = cast(:month_label as text))
                order by month_start, bucket_key
                """;
        caveats.add("急单数量按 pickupname 去重后按月统计；related_count 为当月涉及的计划员数。");
        return new CompiledQuery(sql, params, caveats, "month", false);
    }

    private CompiledQuery sourceFetch(String kind, Map<String, String> params, List<String> caveats) {
        String sql = "wave".equals(kind) ? """
                select btrim(planning_period_code) as planning_period_code,
                  btrim(organization_code) as organization_code,
                  btrim(material) as material,
                  btrim(material_category_lv1) as material_category_lv1,
                  btrim(material_category_lv2) as material_category_lv2,
                  btrim(material_category_lv3) as material_category_lv3,
                  left(cast(week_start as text), 10) as week_start,
                  coalesce(bucket_qty, 0) as bucket_qty,
                  btrim(source_code) as source_code,
                  btrim(planner_code) as planner_code
                from themetis_data.mrp_business_kpi_wave_rate
                where cast(left(cast(week_start as text), 10) as date)
                  between cast(:start_date as date) and cast(:end_date as date)
                  and (cast(:organization_code as text) is null or btrim(cast(:organization_code as text)) = '' or btrim(coalesce(organization_code,'')) = btrim(cast(:organization_code as text)))
                """ : """
                select btrim(planning_period_code) as planning_period_code,
                  btrim(coalesce(organization_code,'')) as organization_code,
                  btrim(material) as material,
                  btrim(coalesce(material_category_lv1,'')) as material_category_lv1,
                  btrim(coalesce(material_category_lv2,'')) as material_category_lv2,
                  btrim(coalesce(material_category_lv3,'')) as material_category_lv3,
                  left(cast(coalesce(week_start, bucket_from_date) as text), 10) as week_start,
                  coalesce(org_bucket_qty, 0) as org_bucket_qty,
                  upper(btrim(coalesce(source_code,''))) as source_code
                from themetis_data.mrp_demand_plan_qty_adj_detail
                where planning_period_code is not null and btrim(planning_period_code) <> ''
                  and material is not null and btrim(material) <> ''
                  and cast(left(cast(coalesce(week_start, bucket_from_date) as text), 10) as date)
                    between cast(:start_date as date) and cast(:end_date as date)
                  and (cast(:organization_code as text) is null or btrim(cast(:organization_code as text)) = '' or btrim(coalesce(organization_code,'')) = btrim(cast(:organization_code as text)))
                """;
        if ("wave".equals(kind)) {
            params.put("start_date", "2026-09-28");
            params.put("end_date", "2026-12-28");
        } else {
            String month = params.get("start_date") == null ? "2026-12" : params.get("start_date").substring(0, 7);
            switch (month) {
                case "2026-10" -> {
                    params.put("start_date", "2026-09-28");
                    params.put("end_date", "2026-10-26");
                }
                case "2026-11" -> {
                    params.put("start_date", "2026-11-02");
                    params.put("end_date", "2026-11-23");
                }
                default -> {
                    params.put("start_date", "2026-11-30");
                    params.put("end_date", "2026-12-28");
                }
            }
        }
        return new CompiledQuery(sql, params, caveats, kind, true);
    }

    private CompiledQuery commit(AskIntent intent, Map<String, String> params, List<String> caveats) {
        caveats.add("分母取供应商承诺与叫料计划的较小值，仅统计分母大于 0 的桶。");
        String sql = """
                with scoped as (
                  select btrim(organization_code) as organization_code,
                    btrim(material) as material,
                    left(cast(bucket_from_date as text), 10) as day,
                    sum(case when upper(btrim(source_code)) = 'RECEIVE' then bucket_qty else 0 end) as actual_qty,
                    sum(case when upper(btrim(source_code)) = 'SYS_FIG_SUPPLIER_COMMIT_QTY' then bucket_qty else 0 end) as supplier_qty,
                    sum(case when upper(btrim(source_code)) = 'SYS_FIG_MATERIAL_CALL_QTY' then bucket_qty else 0 end) as call_qty
                  from themetis_data.mrp_business_delivery_complete_rate
                  where tenant_id = cast(:tenant_id as bigint)
                    and upper(btrim(figure_code)) = 'DUN-WEEK'
                    and material not like '%%COMMIT-DEMO-TOP%%'
                    and (
                      case when cast(:period as text) is not null and btrim(cast(:period as text)) <> '' and %s
                        then lower(btrim(planning_period_code)) = lower(btrim(:period))
                        else cast(left(cast(bucket_from_date as text), 10) as date)
                          between cast(:start_date as date) and cast(:end_date as date)
                      end
                    )
                    and (cast(:organization_code as text) is null or btrim(cast(:organization_code as text)) = '' or btrim(organization_code) = btrim(cast(:organization_code as text)))
                  group by 1, 2, 3
                )
                select day,
                  sum(actual_qty) as actual_qty,
                  sum(least(supplier_qty, call_qty)) as denom_qty,
                  round(100.0 * sum(actual_qty) / nullif(sum(least(supplier_qty, call_qty)), 0), 2) as achieve_rate
                from scoped
                where least(supplier_qty, call_qty) > 0
                group by day
                order by day
                """.formatted(currentSlice(intent) ? "true" : "false");
        return new CompiledQuery(sql, params, caveats, "day", false);
    }

    private CompiledQuery manualRp(AskIntent intent, Map<String, String> params, List<String> caveats) {
        String sql = """
                select to_char(ctp_request_date::date, 'YYYY-MM') as month,
                  count(*) as line_count,
                  count(distinct invoice_id) as doc_count,
                  count(distinct material) as material_count,
                  sum(coalesce(suggested_planned_quantity,0)) as suggested_qty
                from themetis_data.mrp_suggest_pr_detail_t
                where ctp_request_date is not null
                  and ctp_request_date::date between cast(:start_date as date) and cast(:end_date as date)
                  and (cast(:organization_code as text) is null or btrim(cast(:organization_code as text)) = '' or btrim(organization_code) = btrim(cast(:organization_code as text)))
                group by 1
                order by 1
                """;
        return new CompiledQuery(sql, params, caveats, "month", false);
    }

    private CompiledQuery mpsBalance(AskIntent intent, Map<String, String> params, List<String> caveats) {
        String sql = """
                select project_code, planner_code, bk_qty_001 as material_count, bk_qty_002 as total_w4,
                  bk_qty_003 as w1, bk_qty_004 as w2, bk_qty_005 as w3, bk_qty_006 as w4,
                  peak_share, peak_ratio, empty_weeks, balance_rate, grade
                from themetis_data.mps_operation_balance_project
                where workbench_code = 'MASTER_PRODUCTION_SCHEDULE'
                  and (cast(:period as text) is null
                    or planning_period_code = cast(:period as text)
                    or planning_period_code = 'W-' || replace(cast(:period as text), 'W-', ''))
                order by bk_qty_002 desc
                """;
        caveats.add("planner_code 属于计划员标识，回答中仅用于分组，不展开个人信息。");
        return new CompiledQuery(sql, params, caveats, "project", false);
    }

    private CompiledQuery onhand(AskIntent intent, Map<String, String> params, List<String> caveats) {
        caveats.add("实际库存使用 unrestricted_quantity；已限定最新快照。");
        boolean top = intent.topN() != null || "material".equals(intent.groupBy());
        String sql = top ? """
                select material, sum(unrestricted_quantity) as unrestricted_quantity
                from themetis_data.stg_onhand_inventory
                where tenant_id = cast(:tenant_id as bigint)
                  and period_code = :period
                group by material
                order by unrestricted_quantity desc
                limit cast(:limit as int)
                """ : """
                select period_code, sum(unrestricted_quantity) as unrestricted_quantity,
                  sum(inspection_quantity) as inspection_quantity, count(*) as row_count
                from themetis_data.stg_onhand_inventory
                where tenant_id = cast(:tenant_id as bigint)
                  and period_code = :period
                group by period_code
                """;
        return new CompiledQuery(sql, params, caveats, top ? "material" : "snapshot", false);
    }

    private CompiledQuery available(AskIntent intent, Map<String, String> params, List<String> caveats) {
        caveats.add("大表查询已按供应日期过滤。");
        boolean top = intent.topN() != null || "material".equals(intent.groupBy());
        String sql = top ? """
                select material, sum(available_quantity) as available_quantity
                from themetis_data.pe_available_inventory
                where tenant_id = cast(:tenant_id as bigint)
                  and supply_date between cast(:start_date as date) and cast(:end_date as date)
                group by material
                order by available_quantity desc
                limit cast(:limit as int)
                """ : """
                select to_char(supply_date, 'YYYY-MM') as month, sum(available_quantity) as available_quantity
                from themetis_data.pe_available_inventory
                where tenant_id = cast(:tenant_id as bigint)
                  and supply_date between cast(:start_date as date) and cast(:end_date as date)
                group by 1
                order by 1
                """;
        return new CompiledQuery(sql, params, caveats, top ? "material" : "month", false);
    }

    private CompiledQuery purchase(AskIntent intent, Map<String, String> params, List<String> caveats) {
        caveats.add("supplier_no、project_code 可能大量为空。");
        String sql = """
                select material, sum(required_quantity) as required_quantity, count(*) as line_count
                from themetis_data.pe_purchase_order
                where tenant_id = cast(:tenant_id as bigint)
                  and promise_delivery_date between cast(:start_date as date) and cast(:end_date as date)
                group by material
                order by required_quantity desc
                limit cast(:limit as int)
                """;
        return new CompiledQuery(sql, params, caveats, "material", false);
    }

    private CompiledQuery sales(AskIntent intent, Map<String, String> params, List<String> caveats) {
        caveats.add("需求/发货数量可能大量为空，合计前请结合非空覆盖率。");
        String sql = """
                select order_type_code,
                  count(distinct order_no) as order_count,
                  sum(required_quantity) as required_quantity,
                  sum(shipped_quantity) as shipped_quantity
                from themetis_data.stg_sales_order
                where tenant_id = cast(:tenant_id as bigint)
                  and period_code = :period
                group by order_type_code
                order by order_count desc
                """;
        return new CompiledQuery(sql, params, caveats, "order_type_code", false);
    }

    private static String safeGroup(String groupBy, String fallback) {
        return switch (groupBy) {
            case "planning_type", "demand_type", "demand_object", "project_code" -> groupBy;
            default -> fallback;
        };
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static boolean currentSlice(AskIntent intent) {
        String q = intent.question() == null ? "" : intent.question();
        if (q.contains("趋势") || q.contains("各期") || q.contains("各月") || q.contains("按月")
                || q.contains("历史") || q.contains("走势")) {
            return false;
        }
        return intent.groupBy() == null || "project_code".equals(intent.groupBy());
    }

    private static boolean mentionsExplicitMonth(AskIntent intent) {
        String q = intent.question() == null ? "" : intent.question();
        return q.contains("10月") || q.contains("11月") || q.contains("12月")
                || q.contains("十月") || q.contains("十一月") || q.contains("十二月");
    }

    private static String monthLabel(AskIntent intent, Map<String, String> params) {
        String q = intent.question() == null ? "" : intent.question();
        if (q.contains("各月") || q.contains("按月") || q.contains("趋势")) {
            return null;
        }
        String start = params.get("start_date");
        String end = params.get("end_date");
        if (start == null || end == null || start.length() < 7 || end.length() < 7) {
            return null;
        }
        if (!start.substring(0, 7).equals(end.substring(0, 7))) {
            return null;
        }
        return Integer.parseInt(start.substring(5, 7)) + "月";
    }
}
