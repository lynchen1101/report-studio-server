-- 在制工单执行监控数据集
-- 工单量、制造数量合计直接取 erp_production_order；不再读取旧的预汇总表。
-- 日均计划产出 = product_quantity / (计划完工日期 - 计划开工日期 + 1)。
-- 开工延期：计划开工次日至计划完工当日，累计产出低于截至观察日应完成量时，
--           延期天数 = ceil(差异数量 / 日均计划产出)。
-- 完工延期：超过计划完工日期仍未完成时，
--           延期天数 = ceil(未完成数量 / 日均计划产出)。
-- 未到期数：在计划期间内完成的数量（未到期完工订单数和对应数量）。
with bounds as (
  select
    coalesce(cast(:start_date as date), current_date - 59) as start_date,
    coalesce(cast(:end_date as date), current_date) as end_date
),
base_orders as (
  select
    o.production_order_no,
    o.supply_unit_code,
    coalesce(nullif(o.project_code, ''), '未分配') as project,
    o.planned_start_date::date as start_date,
    o.planned_end_date::date as end_date,
    greatest(coalesce(o.product_quantity, 0), 0) as product_quantity,
    least(
      greatest(coalesce(o.completed_quantity, 0), 0),
      greatest(coalesce(o.product_quantity, 0), 0)
    ) as completed_quantity,
    o.closed_at::date as closed_date
  from themetis_erp.erp_production_order o
  cross join bounds b
  where o.tenant_id = 100008
    and o.planned_start_date::date <= b.end_date
    and o.planned_end_date::date >= b.start_date
    and (
      cast(:organization_code as text) is null
      or o.supply_unit_code = cast(:organization_code as text)
    )
),
order_metrics as (
  select
    o.*,
    greatest(o.end_date - o.start_date + 1, 1) as plan_days,
    case
      when o.product_quantity > 0 then
        o.product_quantity / greatest(o.end_date - o.start_date + 1, 1)
      else 0
    end as daily_plan,
    greatest(o.product_quantity - o.completed_quantity, 0) as remaining_quantity
  from base_orders o
  where (
      cast(:factory as text) is null
      or o.supply_unit_code = cast(:factory as text)
    )
    and (
      cast(:project as text) is null
      or o.project = cast(:project as text)
    )
),
progress as (
  select
    m.*,
    case
      when current_date > m.start_date
        and current_date <= m.end_date
        and m.daily_plan > 0
      then least(m.product_quantity, (current_date - m.start_date) * m.daily_plan)
      else 0
    end as expected_quantity
  from order_metrics m
),
classified as (
  select
    p.*,
    case
      when p.daily_plan > 0
        and current_date > p.start_date
        and current_date <= p.end_date
        and p.expected_quantity > p.completed_quantity
      then ceil((p.expected_quantity - p.completed_quantity) / p.daily_plan)::int
      else 0
    end as start_delay_days,
    case
      when p.daily_plan > 0
        and current_date > p.end_date
        and p.remaining_quantity > 0
      then ceil(p.remaining_quantity / p.daily_plan)::int
      else 0
    end as done_delay_days,
    case
      when p.product_quantity > 0
        and p.completed_quantity >= p.product_quantity
        and coalesce(p.closed_date, current_date) <= p.end_date
      then 1
      else 0
    end as on_time_completed_order,
    case
      when p.product_quantity > 0
        and p.completed_quantity >= p.product_quantity
        and coalesce(p.closed_date, current_date) <= p.end_date
      then p.completed_quantity
      when p.completed_quantity > 0
        and p.completed_quantity < p.product_quantity
        and current_date <= p.end_date
      then p.completed_quantity
      else 0
    end as on_time_completed_quantity
  from progress p
),
kpi as (
  select
    count(*)::numeric as open_item_count,
    coalesce(sum(product_quantity), 0) as manufactured_quantity,
    count(*) filter (where start_delay_days > 0)::numeric as start_overdue_count,
    count(*) filter (where done_delay_days > 0)::numeric as done_overdue_count
  from classified
),
overdue_agg as (
  select
    count(*) filter (where start_delay_days between 1 and 1)::numeric as s1,
    count(*) filter (where start_delay_days between 2 and 2)::numeric as s2,
    count(*) filter (where start_delay_days between 3 and 3)::numeric as s3,
    count(*) filter (where start_delay_days > 3)::numeric as s3p,
    count(*) filter (where done_delay_days between 1 and 1)::numeric as f1,
    count(*) filter (where done_delay_days between 2 and 2)::numeric as f2,
    count(*) filter (where done_delay_days between 3 and 3)::numeric as f3,
    count(*) filter (where done_delay_days > 3)::numeric as f3p
  from classified
),
matrix_agg as (
  select
    supply_unit_code as factory,
    project,
    count(*)::numeric as total_orders,
    coalesce(sum(product_quantity), 0) as total_quantity,
    count(*) filter (where start_delay_days between 1 and 1)::numeric as s1,
    count(*) filter (where start_delay_days between 2 and 2)::numeric as s2,
    count(*) filter (where start_delay_days between 3 and 3)::numeric as s3,
    count(*) filter (where start_delay_days > 3)::numeric as s3p,
    coalesce(sum(on_time_completed_order), 0)::numeric as s_unlisted,
    coalesce(sum(remaining_quantity), 0) as f0,
    coalesce(sum(case when done_delay_days between 1 and 1 then remaining_quantity else 0 end), 0) as f1,
    coalesce(sum(case when done_delay_days between 2 and 2 then remaining_quantity else 0 end), 0) as f2,
    coalesce(sum(case when done_delay_days between 3 and 3 then remaining_quantity else 0 end), 0) as f3,
    coalesce(sum(case when done_delay_days > 3 then remaining_quantity else 0 end), 0) as f3p,
    coalesce(sum(on_time_completed_quantity), 0) as f_unlisted
  from classified
  group by supply_unit_code, project
),
matrix_ordered as (
  select
    m.*,
    row_number() over (order by m.factory, m.project)::int as group_no
  from matrix_agg m
)
select grain, series_key, bucket_key, sort_no, metric_num, metric_num2, metric_text, attrs
from (
  select 'kpi'::text as grain, ''::text as series_key, 'open_days'::text as bucket_key, 0 as sort_no,
         open_item_count as metric_num, null::numeric as metric_num2,
         '在制工单条目数'::text as metric_text, '{}'::jsonb as attrs
  from kpi
  union all
  select 'kpi', '', 'fg_qty', 1, manufactured_quantity, null,
         '制造数量合计', '{}'::jsonb
  from kpi
  union all
  select 'kpi', '', 'start_overdue', 2, start_overdue_count, null,
         '开工过期工单数（口径内）', '{}'::jsonb
  from kpi
  union all
  select 'kpi', '', 'done_overdue', 3, done_overdue_count, null,
         '完工过期工单数（口径内）', '{}'::jsonb
  from kpi
  union all
  select 'overdue_bar', '开工执行', bucket_key, sort_no, metric_num, null, null, '{}'::jsonb
  from overdue_agg o
  cross join lateral (
    values
      ('延期1天', 0, o.s1),
      ('延期2天', 1, o.s2),
      ('延期3天', 2, o.s3),
      ('延期大于3天', 3, o.s3p)
  ) b(bucket_key, sort_no, metric_num)
  union all
  select 'overdue_bar', '完工执行', bucket_key, sort_no, metric_num, null, null, '{}'::jsonb
  from overdue_agg o
  cross join lateral (
    values
      ('延期1天', 0, o.f1),
      ('延期2天', 1, o.f2),
      ('延期3天', 2, o.f3),
      ('延期大于3天', 3, o.f3p)
  ) b(bucket_key, sort_no, metric_num)
  union all
  select 'matrix', '', factory || '|' || project || '|wo',
         (group_no - 1) * 2, null::numeric, null::numeric, '工单条目数量',
         jsonb_build_object(
           'factory', factory,
           'project', project,
           'metric', '工单条目数量',
           'total', total_orders,
           's1', s1,
           's2', s2,
           's3', s3,
           's3p', s3p,
           'sUnlisted', s_unlisted,
           'f0', f0,
           'f1', f1,
           'f2', f2,
           'f3', f3,
           'f3p', f3p,
           'fUnlisted', f_unlisted
         )
  from matrix_ordered
  union all
  select 'matrix', '', factory || '|' || project || '|fg',
         (group_no - 1) * 2 + 1, null::numeric, null::numeric, '工单制造数量',
         jsonb_build_object(
           'factory', factory,
           'project', project,
           'metric', '工单制造数量',
           'total', total_quantity,
           's1', s1,
           's2', s2,
           's3', s3,
           's3p', s3p,
           'sUnlisted', s_unlisted,
           'f0', f0,
           'f1', f1,
           'f2', f2,
           'f3', f3,
           'f3p', f3p,
           'fUnlisted', f_unlisted
         )
  from matrix_ordered
) result
order by grain, sort_no, bucket_key, series_key
