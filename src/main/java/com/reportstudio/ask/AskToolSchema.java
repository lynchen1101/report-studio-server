package com.reportstudio.ask;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Java 问数引擎向模型暴露的工具契约。参数名与迁移前 Python 工具保持一致。
 */
public final class AskToolSchema {
    private AskToolSchema() {
    }

    public static List<Map<String, Object>> tools() {
        return tools(false);
    }

    public static List<Map<String, Object>> tools(boolean skillsEnabled) {
        List<Map<String, Object>> tools = new ArrayList<>();
        Map<String, Object> searchProps = new LinkedHashMap<>();
        searchProps.put("query", text("要查的业务问题、指标名、报表名、字段名或关键词；建议用精简的业务关键词，不要照搬整段闲聊"));
        searchProps.put("scope", text("可选作用域：aps、aps-guides、report-studio；留空检索全部业务与报表知识"));
        searchProps.put("limit", integer("返回片段数，默认 6，最多 10"));
        tools.add(tool("search_knowledge",
                "先检索统一 LLM Wiki（APS 原始知识、APS 精炼指南、Report Studio 运营报表知识）。"
                        + "返回最相关片段的 id、标题、章节、摘要和作用域；需要完整内容时再用 read_knowledge 读取。"
                        + "口径、算法、日期、欠料、页面、字段、表结构、数据集和 SQL 等问题都应先检索知识，不要凭记忆或元数据猜测。"
                        + "该工具只读本地知识，不执行 SQL、不访问业务数据。",
                searchProps, List.of("query")));
        tools.add(tool("read_knowledge",
                "读取 search_knowledge 返回的一个知识片段全文。id 必须来自检索结果；不要在未检索时编造 id。",
                Map.of("id", text("search_knowledge 返回的片段 id")), List.of("id")));
        tools.add(tool("get_published_catalog",
                "读取当前已发布语义目录，包含版本、指标、别名和术语。用于数据查询或能力说明；"
                        + "纯口径/机制解释且 skill 或文档已回答时无需调用。",
                Map.of(), List.of()));

        tools.add(tool("get_published_metric",
                "读取某个已发布指标的完整口径。",
                Map.of("metric_id", text("已发布指标 id")),
                List.of("metric_id")));

        tools.add(tool("get_published_example",
                "读取标准问法和对应 SemanticQuery。",
                Map.of("example_id", text("已发布样例 id")),
                List.of("example_id")));

        Map<String, Object> metricQuestion = Map.of(
                "question", text("用户问题，可带上下文改写后的完整问法"),
                "metric_id", text("已发布指标 id；空字符串表示自动匹配"));
        tools.add(tool("compile_metric_sql",
                "按已发布口径把问题编译成只读 SQL，不执行查询。",
                metricQuestion, List.of("question")));
        tools.add(tool("run_certified_query",
                "执行已发布口径的认证查询，并返回可追溯结果。matched=true 时立即得到最终答案，不要再调用其他工具。",
                metricQuestion, List.of("question")));

        Map<String, Object> respondProps = new LinkedHashMap<>();
        respondProps.put("kind", Map.of(
                "type", "string",
                "enum", List.of("clarification", "capability", "not_found", "general"),
                "description", "非数据类结论类型；数据类问题不要调用"));
        respondProps.put("conclusion", text("给用户的简洁结论"));
        respondProps.put("missing_fields", Map.of(
                "type", "array",
                "items", Map.of("type", "string"),
                "description", "clarification 时缺少的条件，例如统计对象、时间范围、分组维度"));
        tools.add(tool("respond",
                "登记非数据类终态结论：澄清、能力说明、无法回答或一般对话。数据类问题不要调用。",
                respondProps, List.of("kind", "conclusion")));

        if (skillsEnabled) {
            tools.add(tool("run_report_sql",
                    "按已加载的 aps-plan-ask 运营报表知识生成并执行只读 SELECT 查询。"
                            + "仅用于 Report Studio 已收录运营报表统计，只能访问知识中已收录的 13 张物理表，必须写全 schema.table，"
                            + "并保留租户、期次/日期、状态、图码、有效组件等知识中定义的限制。"
                            + "调用前先用 search_knowledge 核对相关指标卡、表结构和 SQL 分册；"
                            + "SQL 必须使用真实值，不要提交 :参数 占位符。成功后会直接返回行数据和图表数据，不需要用户确认。",
                    Map.of("sql", text("已按报表知识核对过的只读 SELECT/WITH SQL，表名必须为 schema.table")),
                    List.of("sql")));

            tools.add(tool("run_workbench_sql",
                    "直接只读查询 APS 工作台/引擎输出数据（themetis_data、themetis_md、themetis_erp、themetis_scp 下的业务表，例如 pe_material_pegging）。"
                            + "不受 Report Studio 13 张运营报表表限制。调用前先用 search_knowledge 核对表结构、字段含义和批次/实例取数规则；"
                            + "必须写全 schema.table，必须带当前 tenant_id 过滤；涉及 pe_material_pegging 时先用 pe_run_batch 确定 run_batch_id 并在 SQL 中按批次限定。"
                            + "只允许单条只读 SELECT/WITH；明细加 LIMIT，不要无过滤扫描大表或跨批次汇总。"
                            + "该工具不会立即结束本轮：返回行数据后可以继续查询，最后必须调用 respond(kind=\"general\", conclusion=...) 给出结论，系统会展示本轮最近一次工作台查询结果。",
                    Map.of("sql", text("只读 SELECT/WITH SQL，表名必须为 schema.table，必须带当前租户和批次等限制")),
                    List.of("sql")));

            tools.add(tool("load_skill",
                    "读取一个已配置的专家 skill 的完整指令、适用范围和参考文件清单。"
                            + "当问题属于某个可用 skill 的范围且该 skill 尚未自动加载时使用。"
                            + "如果系统提示已标注该 skill 本次已自动加载，无需重复调用。",
                    Map.of("name", text("skill 名称，例如 aps-plan-ask")),
                    List.of("name")));

            Map<String, Object> referenceProps = new LinkedHashMap<>();
            referenceProps.put("skill_name", text("skill 名称；只有一个可用 skill 时可省略"));
            referenceProps.put("path", text("参考文件路径，例如 references/03-engines.md"));
            tools.add(tool("read_skill_reference",
                    "读取已加载 skill 的参考文件。仅支持该 skill 的 references 目录下文件，路径可带 references/ 前缀。"
                            + "只在已加载的 SKILL.md 不足以确认关键事实、版本或边界时使用；优先只读最相关的一份，"
                            + "已足够回答就停止，不要通读全部参考。",
                    referenceProps, List.of("path")));
        }
        return List.copyOf(tools);
    }

    private static Map<String, Object> tool(String name, String description,
                                            Map<String, Object> properties, List<String> required) {
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("type", "object");
        parameters.put("properties", new LinkedHashMap<>(properties));
        if (!required.isEmpty()) {
            parameters.put("required", required);
        }
        Map<String, Object> function = new LinkedHashMap<>();
        function.put("name", name);
        function.put("description", description);
        function.put("parameters", parameters);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", "function");
        out.put("function", function);
        return out;
    }

    private static Map<String, Object> text(String description) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", "string");
        out.put("description", description);
        return out;
    }

    private static Map<String, Object> integer(String description) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", "integer");
        out.put("description", description);
        return out;
    }

}
