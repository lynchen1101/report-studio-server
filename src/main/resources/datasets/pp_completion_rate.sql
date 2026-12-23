with bounds as (
  select
    coalesce(cast(:start_date as date), current_date - 59) as start_date,
    coalesce(cast(:end_date as date), current_date) as end_date
),
orders as (
  select
    o.production_order_no,
    o.supply_unit_code,
    o.product_material,
    o.order_status,
    o.planned_end_date::date as planned_end_date,
    o.closed_at,
    o.closed_at::date as closed_date,
    coalesce(o.product_quantity, 0) as product_quantity,
    coalesce(o.completed_quantity, 0) as completed_quantity,
    m.planner_code as planner
  from themetis_erp.erp_production_order o
  left join lateral (
    select mat.planner_code
    from themetis_md.md_material mat
    where mat.tenant_id = o.tenant_id
      and mat.material = o.product_material
      and mat.supply_unit_code = o.supply_unit_code
    order by mat.id desc
    limit 1
  ) m on true
  cross join bounds b
  where o.tenant_id = 100008
    and o.planned_end_date::date between b.start_date and b.end_date
    and (
      cast(:organization_code as text) is null
      or o.supply_unit_code = cast(:organization_code as text)
    )
    and (
      cast(:planner as text) is null
      or m.planner_code = cast(:planner as text)
    )
),
kpi as (
  select
    count(*)::numeric as total_count,
    count(*) filter (where order_status = 'COMPLETED')::numeric as done_count,
    coalesce(sum(product_quantity), 0) as total_qty,
    coalesce(sum(completed_quantity) filter (where order_status = 'COMPLETED'), 0) as done_qty
  from orders
),
days as (
  select generate_series(b.start_date, b.end_date, interval '1 day')::date as day
  from bounds b
  where b.start_date <= b.end_date
),
trend as (
  select
    d.day,
    count(o.production_order_no) filter (where o.planned_end_date <= d.day)::numeric as due_count,
    count(o.production_order_no) filter (
      where o.order_status = 'COMPLETED' and o.closed_date <= d.day
    )::numeric as done_count,
    coalesce(sum(o.product_quantity) filter (where o.planned_end_date <= d.day), 0) as due_qty,
    coalesce(sum(o.completed_quantity) filter (
      where o.order_status = 'COMPLETED' and o.closed_date <= d.day
    ), 0) as done_qty
  from days d
  left join orders o on true
  group by d.day
),
detail as (
  select
    o.*,
    row_number() over (order by o.planned_end_date, o.production_order_no) as rn
  from orders o
),
org_options as (
  select distinct supply_unit_code
  from orders
  where supply_unit_code is not null and supply_unit_code <> ''
),
planner_options as (
  select distinct planner
  from orders
  where planner is not null and planner <> ''
)
select grain, series_key, bucket_key, sort_no, metric_num, metric_num2, metric_text, attrs, organization_code
from (
  select
    'kpi'::text as grain,
    ''::text as series_key,
    'wo_count'::text as bucket_key,
    1 as sort_no,
    case when total_count = 0 then null else round(100 * done_count / total_count, 2) end as metric_num,
    done_count as metric_num2,
    trim(to_char(total_count, 'FM9999999990')) as metric_text,
    '{}'::text as attrs,
    null::text as organization_code
  from kpi
  union all
  select
    'kpi',
    '',
    'wo_qty',
    2,
    case when total_qty = 0 then null else round(100 * done_qty / total_qty, 2) end,
    done_qty,
    trim(to_char(total_qty, 'FM9999999990.######')),
    '{}',
    null
  from kpi
  union all
  select
    'kpi',
    '',
    'total',
    3,
    total_count,
    null,
    null,
    '{}',
    null
  from kpi
  union all
  select
    'trend',
    'count_rate',
    to_char(day, 'YYYY-MM-DD'),
    100 + row_number() over (order by day),
    case when due_count = 0 then null else round(100 * done_count / due_count, 2) end,
    done_count,
    trim(to_char(due_count, 'FM9999999990')),
    '{}',
    null
  from trend
  union all
  select
    'trend',
    'qty_rate',
    to_char(day, 'YYYY-MM-DD'),
    200 + row_number() over (order by day),
    case when due_qty = 0 then null else round(100 * done_qty / due_qty, 2) end,
    done_qty,
    trim(to_char(due_qty, 'FM9999999990.######')),
    '{}',
    null
  from trend
  union all
  select
    'table_row',
    '',
    production_order_no,
    1000 + rn,
    completed_quantity,
    product_quantity,
    order_status,
    json_build_object(
      'org', supply_unit_code,
      'wo', production_order_no,
      'item', product_material,
      'planner', planner,
      'qty', product_quantity,
      'done', completed_quantity,
      'status', order_status,
      'planEnd', to_char(planned_end_date, 'YYYY-MM-DD'),
      'finish', to_char(closed_at, 'YYYY-MM-DD HH24:MI:SS')
    )::text,
    supply_unit_code
  from detail
  union all
  select
    'option',
    'org',
    supply_unit_code,
    3000 + row_number() over (order by supply_unit_code),
    null,
    null,
    supply_unit_code,
    json_build_object('org', supply_unit_code)::text,
    supply_unit_code
  from org_options
  union all
  select
    'option',
    'planner',
    planner,
    4000 + row_number() over (order by planner),
    null,
    null,
    planner,
    json_build_object('planner', planner)::text,
    null
  from planner_options
) board
order by sort_no
