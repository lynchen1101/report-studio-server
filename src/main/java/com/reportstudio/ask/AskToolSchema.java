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

        tools.add(tool("search_ask_tables",
                "按检索索引和关键词搜索问数可用的物理表，并返回相关文档、术语和已确认问句-SQL 样例。"
                        + "已屏蔽表不会返回。用于具体数据或探索性取数；纯口径解释已有 skill/文档答案时不要调用。",
                Map.of("query", text("检索关键词或用户问题")), List.of()));

        tools.add(tool("describe_ask_table",
                "读取一张可用表的字段、注释、约束、索引和关联。schema_name 为所属 schema。",
                Map.of("schema_name", text("schema 名称"), "table", text("表名")),
                List.of("schema_name", "table")));

        Map<String, Object> preview = new LinkedHashMap<>();
        preview.put("sql", text("只读 SELECT SQL，必须使用 schema.table"));
        preview.put("final", bool("是否为直接回答用户问题的主查询。主查询必须为 true；true 后立即结束规划"));
        tools.add(tool("run_readonly_sql",
                "预览一条只读 SQL，用于已发布口径未覆盖的问题。确认前不会执行，也不会返回数据。主查询请传 final=true。",
                preview, List.of("sql")));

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

    private static Map<String, Object> bool(String description) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", "boolean");
        out.put("description", description);
        return out;
    }
}
