-- 齐套运营看板数据集
-- 原有 KPI、分布和明细口径保持兼容，新增按工单数量加权的任务令时齐套口径：
--   缺料量 = sum((1 - min(issued_quantity / required_quantity)) * product_quantity)
--   齐套率 = sum(min(issued_quantity / required_quantity) * product_quantity) / sum(product_quantity)
--   任务令时欠齐套率 = 缺料量 / 工单量 = 1 - 齐套率
-- 单行发料比例限制在 [0, 1]，required_quantity 不大于 0 时按已满足处理。
with bounds as (
  select
    coalesce(cast(:start_date as date), current_date - 59) as start_date,
    coalesce(cast(:end_date as date), current_date) as end_date
),
orders as (
  select
    o.tenant_id,
    o.production_order_no,
    o.supply_unit_code,
    o.product_material,
    o.production_order_type,
    o.order_status,
    o.product_quantity,
    coalesce(o.planned_start_date, o.planned_end_date)::date as task_date,
    o.planned_end_date,
    m.planner_code as planner,
    case when o.order_status = 'COMPLETED' then '已完工' else '未完工' end as done_status,
    case
      when o.planned_end_date < current_timestamp and o.order_status <> 'COMPLETED' then '过期'
      else '未过期'
    end as overdue_flag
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
    and (
      cast(:wo_type as text) is null
      or o.production_order_type = cast(:wo_type as text)
    )
),
materials as (
  select
    c.production_order_no,
    c.material,
    coalesce(sum(c.required_quantity), 0) as required_quantity,
    coalesce(sum(c.issued_quantity), 0) as issued_quantity
  from themetis_erp.erp_production_order_component c
  where c.tenant_id = 100008
    and coalesce(c.delete_flag, '') <> 'X'
  group by c.production_order_no, c.material
),
component_stat as (
  select
    production_order_no,
    bool_and(required_quantity <= issued_quantity) as kitted,
    coalesce(sum(issued_quantity), 0) > 0 as fed
  from materials
  group by production_order_no
),
order_ratio as (
  select
    c.tenant_id,
    c.production_order_no,
    coalesce(min(
      case
        when coalesce(c.required_quantity, 0) <= 0 then 1
        else least(1, greatest(0, coalesce(c.issued_quantity, 0) / c.required_quantity))
      end
    ), 0) as kit_ratio
  from themetis_erp.erp_production_order_component c
  where c.tenant_id = 100008
    and coalesce(c.delete_flag, '') <> 'X'
  group by c.tenant_id, c.production_order_no
),
board_orders as (
  select
    o.*,
    coalesce(s.kitted, false) as kitted,
    case when coalesce(s.fed, false) then '已发料' else '未发料' end as feed_status,
    case when coalesce(s.kitted, false) then '齐套' else '不齐套' end as kit_status,
    coalesce(r.kit_ratio, 0) as kit_ratio,
    coalesce(o.product_quantity, 0) * coalesce(r.kit_ratio, 0) as kitted_quantity,
    coalesce(o.product_quantity, 0) * (1 - coalesce(r.kit_ratio, 0)) as shortage_quantity
  from orders o
  left join component_stat s on s.production_order_no = o.production_order_no
  left join order_ratio r
    on r.tenant_id = o.tenant_id
   and r.production_order_no = o.production_order_no
  where (
      cast(:done_status as text) is null
      or o.done_status = cast(:done_status as text)
    )
    and (
      cast(:overdue_flag as text) is null
      or o.overdue_flag = cast(:overdue_flag as text)
    )
    and (
      cast(:feed_status as text) is null
      or case when coalesce(s.fed, false) then '已发料' else '未发料' end = cast(:feed_status as text)
    )
),
kpi as (
  select
    count(*)::numeric as total_count,
    count(*) filter (where kitted)::numeric as kit_count,
    count(*) filter (where overdue_flag = '过期')::numeric as overdue_count,
    count(*) filter (where done_status = '已完工')::numeric as done_count,
    count(*) filter (where feed_status = '已发料')::numeric as fed_count,
    coalesce(sum(product_quantity), 0) as order_quantity,
    coalesce(sum(kitted_quantity), 0) as kitted_quantity,
    coalesce(sum(shortage_quantity), 0) as shortage_quantity
  from board_orders
),
daily as (
  select
    task_date,
    sum(product_quantity) as order_quantity,
    sum(kitted_quantity) as kitted_quantity,
    sum(shortage_quantity) as shortage_quantity,
    (300 + row_number() over (order by task_date))::int as sort_no
  from board_orders
  group by task_date
),
type_dist as (
  select
    coalesce(nullif(production_order_type, ''), '未维护') as wo_type,
    count(*)::numeric as n
  from board_orders
  group by 1
)
select grain, series_key, bucket_key, sort_no, metric_num, metric_num2, metric_text, attrs, organization_code
from (
  select 'kpi'::text as grain, ''::text as series_key, 'total'::text as bucket_key, 1 as sort_no,
         total_count as metric_num, null::numeric as metric_num2, null::text as metric_text,
         '{}'::text as attrs, null::text as organization_code
  from kpi
  union all
  select 'kpi', '', 'kit_qty', 2, kit_count, null, null, '{}', null from kpi
  union all
  select 'kpi', '', 'kit_rate', 3,
         case when total_count = 0 then null else round(100 * kit_count / total_count, 2) end,
         kit_count, trim(to_char(total_count, 'FM9999999990')), '{}', null
  from kpi
  union all
  select 'kpi', '', 'overdue', 4, overdue_count, null, null, '{}', null from kpi
  union all
  select 'kpi', '', 'done', 5, done_count, null, null, '{}', null from kpi
  union all
  select 'kpi', '', 'shortage_rate', 6,
         case when order_quantity = 0 then null
              else round(100 * shortage_quantity / order_quantity, 2) end,
         round(shortage_quantity, 2),
         trim(to_char(order_quantity, 'FM9999999990')),
         json_build_object(
           'sub',
           '缺料量 ' || trim(to_char(shortage_quantity, 'FM999999999990.00'))
             || ' / 工单量 ' || trim(to_char(order_quantity, 'FM9999999990'))
         )::text,
         null
  from kpi
  union all
  select 'donut', '工单类型分布', wo_type, 100 + row_number() over (order by n desc, wo_type),
         case when (select total_count from kpi) = 0 then null
              else round(100 * n / (select total_count from kpi), 2) end,
         n, null, '{}', null
  from type_dist
  union all
  select 'donut', '完工状态分布', '已完工', 200,
         case when total_count = 0 then null else round(100 * done_count / total_count, 2) end,
         done_count, null, '{}', null
  from kpi
  union all
  select 'donut', '完工状态分布', '未完工', 201,
         case when total_count = 0 then null else round(100 * (total_count - done_count) / total_count, 2) end,
         total_count - done_count, null, '{}', null
  from kpi
  union all
  select 'donut', '投料状态分布', '已发料', 210,
         case when total_count = 0 then null else round(100 * fed_count / total_count, 2) end,
         fed_count, null, '{}', null
  from kpi
  union all
  select 'donut', '投料状态分布', '未发料', 211,
         case when total_count = 0 then null else round(100 * (total_count - fed_count) / total_count, 2) end,
         total_count - fed_count, null, '{}', null
  from kpi
  union all
  select 'donut', '是否过期分布', '过期', 220,
         case when total_count = 0 then null else round(100 * overdue_count / total_count, 2) end,
         overdue_count, null, '{}', null
  from kpi
  union all
  select 'donut', '是否过期分布', '未过期', 221,
         case when total_count = 0 then null else round(100 * (total_count - overdue_count) / total_count, 2) end,
         total_count - overdue_count, null, '{}', null
  from kpi
  union all
  select 'donut', '齐套 / 不齐套', '齐套', 230,
         case when total_count = 0 then null else round(100 * kit_count / total_count, 2) end,
         kit_count, null, '{}', null
  from kpi
  union all
  select 'donut', '齐套 / 不齐套', '不齐套', 231,
         case when total_count = 0 then null else round(100 * (total_count - kit_count) / total_count, 2) end,
         total_count - kit_count, null, '{}', null
  from kpi
  union all
  select 'task_bar', '工单量', to_char(task_date, 'YYYY-MM-DD'), sort_no,
         order_quantity, null::numeric, null::text, '{}'::text, null::text
  from daily
  union all
  select 'task_bar', '缺料量', to_char(task_date, 'YYYY-MM-DD'), sort_no,
         round(shortage_quantity, 2), null::numeric, null::text, '{}'::text, null::text
  from daily
  union all
  select 'task_line', '齐套率', to_char(task_date, 'YYYY-MM-DD'), sort_no,
         case when order_quantity = 0 then null
              else round(100 * kitted_quantity / order_quantity, 2) end,
         null::numeric, null::text, '{}'::text, null::text
  from daily
  union all
  select 'detail', '', production_order_no,
         1000 + row_number() over (order by production_order_no),
         case when kitted then 1 else 0 end,
         1,
         kit_status,
         json_build_object(
           'org', supply_unit_code,
           'wo', production_order_no,
           'item', product_material,
           'planner', planner,
           'woType', production_order_type,
           'done', done_status,
           'feed', feed_status,
           'overdue', overdue_flag,
           'kit', kit_status,
           'planEnd', to_char(planned_end_date, 'YYYY-MM-DD')
         )::text,
         supply_unit_code
  from board_orders
  union all
  select 'detail_total', '', '合计', 9000,
         case when total_count = 0 then null else round(100 * kit_count / total_count, 2) end,
         total_count,
         trim(to_char(kit_count, 'FM9999999990')),
         json_build_object('groups', total_count)::text,
         null
  from kpi
) board
order by sort_no
