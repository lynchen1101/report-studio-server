-- 未完工工单分析看板数据集
-- 直接读取 erp_production_order / erp_production_order_component，不再读取旧预汇总表。
-- 未完工口径：order_status <> 'COMPLETED'；
-- 过期口径：未完工且 planned_end_date < 当前时间；
-- 已投料口径：该工单下有效物料的 issued_quantity 合计 > 0，否则为未投料。
with
bounds as (
  select
    coalesce(cast(:start_date as date), current_date - 59) as start_date,
    coalesce(cast(:end_date as date), current_date) as end_date
),
open_orders as (
  select
    o.production_order_no,
    o.supply_unit_code,
    coalesce(nullif(o.project_code, ''), '未分配') as project,
    o.production_order_type as wo_type,
    o.order_status as status,
    o.planned_end_date,
    greatest(coalesce(o.completed_quantity, 0), 0) as completed_quantity
  from themetis_erp.erp_production_order o
  cross join bounds b
  where o.tenant_id = 100008
    and o.order_status <> 'COMPLETED'
    and o.planned_end_date::date between b.start_date and b.end_date
    and (
      cast(:organization_code as text) is null
      or o.supply_unit_code = cast(:organization_code as text)
    )
    and (
      cast(:factory as text) is null
      or o.supply_unit_code = cast(:factory as text)
    )
    and (
      cast(:project as text) is null
      or coalesce(nullif(o.project_code, ''), '未分配') = cast(:project as text)
    )
    and (
      cast(:wo_type as text) is null
      or o.production_order_type = cast(:wo_type as text)
    )
    and (
      cast(:status as text) is null
      or o.order_status = cast(:status as text)
    )
),
component_stat as (
  select
    c.production_order_no,
    coalesce(sum(c.issued_quantity), 0) as issued_quantity
  from themetis_erp.erp_production_order_component c
  where c.tenant_id = 100008
    and coalesce(c.delete_flag, '') <> 'X'
  group by c.production_order_no
),
order_stat as (
  select
    o.*,
    o.planned_end_date < current_timestamp as is_overdue,
    coalesce(c.issued_quantity, 0) > 0 as fed,
    o.planned_end_date::date between date_trunc('week', current_date)::date
      and date_trunc('week', current_date)::date + 6 as is_this_week,
    ((o.planned_end_date::date - date_trunc('week', current_date)::date) / 7)::int as week_offset
  from open_orders o
  left join component_stat c on c.production_order_no = o.production_order_no
),
kpi as (
  select
    count(*)::numeric as open_count,
    count(*) filter (where is_overdue)::numeric as overdue_count,
    count(*) filter (where is_overdue and completed_quantity = 0)::numeric as overdue_unfed_count,
    count(*) filter (where is_this_week)::numeric as week_open_count,
    count(distinct supply_unit_code)::numeric as factory_count
  from order_stat
),
overdue_orders as (
  select
    o.*,
    greatest(1, current_date - o.planned_end_date::date) as overdue_days
  from order_stat o
  where o.is_overdue
),
duration_buckets as (
  select *
  from (values
    ('1-7天', 0, 1, 7),
    ('8-14天', 1, 8, 14),
    ('15-30天', 2, 15, 30),
    ('31-90天', 3, 31, 90),
    ('90天以上', 4, 91, null)
  ) as b(bucket_key, sort_no, lower_days, upper_days)
),
factory_overdue as (
  select
    supply_unit_code,
    count(*)::numeric as overdue_count
  from overdue_orders
  group by supply_unit_code
),
matrix_agg as (
  select
    supply_unit_code,
    count(*)::numeric as open_count,
    count(*) filter (where is_overdue)::numeric as overdue_count,
    count(*) filter (where completed_quantity > 0)::numeric as partial_count,
    count(*) filter (where fed)::numeric as fed_count,
    count(*) filter (where not fed)::numeric as unfed_count,
    count(*) filter (where week_offset = 0 and completed_quantity > 0)::numeric as w0_partial,
    count(*) filter (where week_offset = 0 and fed)::numeric as w0_fed,
    count(*) filter (where week_offset = 0 and not fed)::numeric as w0_unfed,
    count(*) filter (where week_offset = 1 and completed_quantity > 0)::numeric as w1_partial,
    count(*) filter (where week_offset = 1 and fed)::numeric as w1_fed,
    count(*) filter (where week_offset = 1 and not fed)::numeric as w1_unfed,
    count(*) filter (where week_offset = 2 and completed_quantity > 0)::numeric as w2_partial,
    count(*) filter (where week_offset = 2 and fed)::numeric as w2_fed,
    count(*) filter (where week_offset = 2 and not fed)::numeric as w2_unfed
  from order_stat
  group by supply_unit_code
),
matrix_rows as (
  select
    m.*,
    row_number() over (order by m.supply_unit_code)::int as row_no
  from matrix_agg m
),
matrix_total as (
  select
    '合计'::text as factory,
    (select count(*)::numeric from order_stat) as open_count,
    (select count(*)::numeric from order_stat where is_overdue) as overdue_count,
    (select count(*)::numeric from order_stat where completed_quantity > 0) as partial_count,
    (select count(*)::numeric from order_stat where fed) as fed_count,
    (select count(*)::numeric from order_stat where not fed) as unfed_count,
    (select count(*)::numeric from order_stat where week_offset = 0 and completed_quantity > 0) as w0_partial,
    (select count(*)::numeric from order_stat where week_offset = 0 and fed) as w0_fed,
    (select count(*)::numeric from order_stat where week_offset = 0 and not fed) as w0_unfed,
    (select count(*)::numeric from order_stat where week_offset = 1 and completed_quantity > 0) as w1_partial,
    (select count(*)::numeric from order_stat where week_offset = 1 and fed) as w1_fed,
    (select count(*)::numeric from order_stat where week_offset = 1 and not fed) as w1_unfed,
    (select count(*)::numeric from order_stat where week_offset = 2 and completed_quantity > 0) as w2_partial,
    (select count(*)::numeric from order_stat where week_offset = 2 and fed) as w2_fed,
    (select count(*)::numeric from order_stat where week_offset = 2 and not fed) as w2_unfed
)
select grain, series_key, bucket_key, sort_no, metric_num, metric_num2, metric_text, attrs
from (
  select 'kpi'::text as grain, ''::text as series_key, 'open'::text as bucket_key, 0 as sort_no,
         open_count as metric_num, null::numeric as metric_num2,
         '未完工工单份数'::text as metric_text, '{}'::jsonb as attrs
  from kpi
  union all
  select 'kpi', '', 'overdue', 1, overdue_count, null, '过期工单数',
         jsonb_build_object(
           'sub',
           trim(to_char(round(100.0 * overdue_count / nullif(open_count, 0), 1), 'FM999999990.0')) || '%'
         )
  from kpi
  union all
  select 'kpi', '', 'overdue_unfed', 2, overdue_unfed_count, null, '过期未开工',
         jsonb_build_object(
           'sub',
           trim(to_char(round(100.0 * overdue_unfed_count / nullif(overdue_count, 0), 1), 'FM999999990.0')) || '%'
         )
  from kpi
  union all
  select 'kpi', '', 'week_open', 3, week_open_count, null, '本周未完工', '{}'::jsonb
  from kpi
  union all
  select 'kpi', '', 'factories', 4, factory_count, null, '覆盖工厂数', '{}'::jsonb
  from kpi
  union all
  select 'stack', '过期工单', supply_unit_code,
         row_number() over (order by overdue_count desc, supply_unit_code) - 1,
         overdue_count, null::numeric, null::text, '{}'::jsonb
  from factory_overdue
  union all
  select 'bucket_bar', '', b.bucket_key, b.sort_no,
         count(o.production_order_no)::numeric, null::numeric, null::text, '{}'::jsonb
  from duration_buckets b
  left join overdue_orders o
    on o.overdue_days >= b.lower_days
   and (b.upper_days is null or o.overdue_days <= b.upper_days)
  group by b.bucket_key, b.sort_no
  union all
  select 'matrix', '', m.supply_unit_code, m.row_no,
         m.open_count, null::numeric, null::text,
         jsonb_build_object(
           'factory', m.supply_unit_code,
           'project', '未分配',
           'woType', '全部',
           'status', 'RELEASED',
           'open', m.open_count,
           'overdueTotal', m.overdue_count,
           'partial', m.partial_count,
           'fed', m.fed_count,
           'unfed', m.unfed_count,
           'w0Partial', m.w0_partial,
           'w0Fed', m.w0_fed,
           'w0Unfed', m.w0_unfed,
           'w1Partial', m.w1_partial,
           'w1Fed', m.w1_fed,
           'w1Unfed', m.w1_unfed,
           'w2Partial', m.w2_partial,
           'w2Fed', m.w2_fed,
           'w2Unfed', m.w2_unfed
         )
  from matrix_rows m
  union all
  select 'matrix', '', '合计', 9999,
         t.open_count, null::numeric, null::text,
         jsonb_build_object(
           'factory', t.factory,
           'project', '全部',
           'woType', '全部',
           'status', 'RELEASED',
           'open', t.open_count,
           'overdueTotal', t.overdue_count,
           'partial', t.partial_count,
           'fed', t.fed_count,
           'unfed', t.unfed_count,
           'w0Partial', t.w0_partial,
           'w0Fed', t.w0_fed,
           'w0Unfed', t.w0_unfed,
           'w1Partial', t.w1_partial,
           'w1Fed', t.w1_fed,
           'w1Unfed', t.w1_unfed,
           'w2Partial', t.w2_partial,
           'w2Fed', t.w2_fed,
           'w2Unfed', t.w2_unfed
         )
  from matrix_total t
) result
order by grain, sort_no, bucket_key, series_key
