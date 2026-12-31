package com.reportstudio.ask;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.reportstudio.observability.AskMetrics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JavaAskAgentTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private AskDataService askData;
    private AskExploreService explore;
    private SemanticAdminService semantic;
    private AskLlmClient llm;
    private SemanticCatalog view;
    private AskAgent agent;

    @BeforeEach
    void setUp() {
        askData = mock(AskDataService.class);
        explore = mock(AskExploreService.class);
        semantic = mock(SemanticAdminService.class);
        llm = mock(AskLlmClient.class);
        view = mock(SemanticCatalog.class);
        when(view.version()).thenReturn("3.0.7");
        when(view.defaultTenant()).thenReturn("100008");
        when(view.defaultDatasourceId()).thenReturn(2L);
        when(askData.lockedCatalog("3.0.7")).thenReturn(view);
        when(llm.enabled()).thenReturn(true);

        Map<String, Object> metric = new LinkedHashMap<>();
        metric.put("id", "mrp_accuracy");
        metric.put("title", "物料计划准确率");
        metric.put("sampleQuestions", List.of("本期物料计划准确率是多少？"));
        Map<String, Object> catalog = new LinkedHashMap<>();
        catalog.put("semanticVersion", "3.0.7");
        catalog.put("metrics", List.of(metric));
        when(semantic.publishedCatalogForAgent("3.0.7")).thenReturn(catalog);

        agent = new AskAgent(askData, explore, semantic, llm,
                new AskMetrics(), mapper, 8, 120_000L);
    }

    @AfterEach
    void tearDown() {
        AskQueryContext.clear();
    }

    private AskConversationService.Prepared prepared(String question, String selectedMetric,
                                                      Map<String, Object> selectedTable) {
        return new AskConversationService.Prepared(
                "conv-1", question, question, "3.0.7", List.of(),
                selectedMetric, selectedTable, null, 2L, "100008");
    }

    private static Map<String, Object> certifiedResult(String queryId) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("matched", true);
        result.put("certified", true);
        result.put("kind", "certified");
        result.put("metricId", "mrp_accuracy");
        result.put("queryId", queryId);
        result.put("semanticVersion", "3.0.7");
        result.put("tenantId", "100008");
        result.put("datasourceId", 2L);
        result.put("conclusion", "本期物料计划准确率为 95%。");
        result.put("rows", List.of(Map.of("value", 95)));
        return result;
    }

    private static Map<String, Object> previewResult(String sql) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("queryId", "");
        result.put("sql", sql);
        result.put("previewId", "preview-1");
        result.put("needsSqlConfirm", true);
        result.put("matched", true);
        result.put("certified", false);
        result.put("kind", "exploratory");
        result.put("semanticVersion", "3.0.7");
        result.put("tenantId", "100008");
        result.put("datasourceId", 2L);
        result.put("rows", List.of(Map.of("value", 1)));
        result.put("columns", List.of("value"));
        result.put("rowCount", 1);
        result.put("conclusion", "已生成探索性只读 SQL，确认后才会执行查询。");
        return result;
    }

    private static AskLlmClient.ToolCall call(String id, String name, String arguments) {
        return new AskLlmClient.ToolCall(id, name, arguments);
    }

    private static AskLlmClient.ChatResult toolCalls(AskLlmClient.ToolCall... calls) {
        return new AskLlmClient.ChatResult("", List.of(calls), null);
    }

    @Test
    void certifiedToolCallEndsLoopAndForcesSelectedMetric() {
        when(llm.chat(anyList(), anyList())).thenReturn(toolCalls(call(
                "call-1", "run_certified_query",
                "{\"question\":\"本期准确率\",\"metric_id\":\"\"}")));
        when(askData.queryPublished(eq("本期准确率"), eq("mrp_accuracy"), eq("3.0.7")))
                .thenReturn(certifiedResult("q-1"));
        List<Map<String, String>> stages = new ArrayList<>();

        Map<String, Object> answer = agent.ask(
                prepared("本期准确率", "mrp_accuracy", null), stages::add);

        assertEquals("certified", answer.get("kind"));
        assertEquals(true, answer.get("matched"));
        assertEquals(true, answer.get("certified"));
        assertEquals("q-1", answer.get("queryId"));
        assertEquals("java-agent", answer.get("runtime"));
        assertEquals("3.0.7", answer.get("semanticVersion"));
        assertEquals("100008", answer.get("tenantId"));
        verify(askData).queryPublished("本期准确率", "mrp_accuracy", "3.0.7");
        verify(llm, times(1)).chat(anyList(), anyList());
        assertTrue(stages.stream().anyMatch(item -> "plan".equals(item.get("stage"))));
    }

    @Test
    void modelCannotOverrideSelectedMetric() {
        when(llm.chat(anyList(), anyList())).thenReturn(
                toolCalls(call("call-1", "run_certified_query",
                        "{\"question\":\"本期准确率\",\"metric_id\":\"other_metric\"}")),
                toolCalls(call("call-2", "respond",
                        "{\"kind\":\"not_found\",\"conclusion\":\"无法按该指标查询\"}")));

        Map<String, Object> answer = agent.ask(
                prepared("本期准确率", "mrp_accuracy", null), null);

        assertEquals("not_found", answer.get("kind"));
        verify(askData, never()).queryPublished(anyString(), anyString(), anyString());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> errors = (List<Map<String, Object>>) answer.get("toolErrors");
        assertEquals("SELECTED_METRIC_MISMATCH", errors.get(0).get("code"));
        verify(llm, times(2)).chat(anyList(), anyList());
    }

    @Test
    void toolFailureWithoutRespondBecomesUnresolvedNotGeneral() {
        when(askData.queryPublished(eq("本期准确率"), any(), eq("3.0.7")))
                .thenThrow(new IllegalArgumentException("指标服务不可用"));
        when(llm.chat(anyList(), anyList())).thenReturn(
                toolCalls(call("call-1", "run_certified_query", "{\"question\":\"本期准确率\"}")),
                new AskLlmClient.ChatResult("指标服务暂不可用", List.of(), null));

        Map<String, Object> answer = agent.ask(
                prepared("本期准确率", null, null), null);

        assertEquals("unresolved", answer.get("kind"));
        assertEquals(false, answer.get("matched"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> errors = (List<Map<String, Object>>) answer.get("toolErrors");
        assertEquals("run_certified_query", errors.get(0).get("tool"));
        assertEquals("TOOL_REJECTED", errors.get(0).get("code"));
    }

    @Test
    void explanationQuestionSkipsPreflightEvenWithoutReportSkill() {
        when(llm.chat(anyList(), anyList())).thenReturn(
                toolCalls(call("call-1", "respond",
                        "{\"kind\":\"general\",\"conclusion\":\"这是口径解释，不执行取数\"}")));

        Map<String, Object> answer = agent.ask(
                prepared("为什么本期准确率会下降？", null, null), null);

        assertEquals("general", answer.get("kind"));
        assertEquals("这是口径解释，不执行取数", answer.get("conclusion"));
        verify(askData, never()).compilePublished(anyString(), any(), anyString());
        verify(askData, never()).queryPublished(anyString(), any(), anyString());
    }

    @Test
    void toolErrorThenExplicitRespondIsNotADataAnswer() {
        when(askData.queryPublished(eq("本期准确率"), any(), eq("3.0.7")))
                .thenThrow(new IllegalArgumentException("指标服务不可用"));
        when(llm.chat(anyList(), anyList())).thenReturn(
                toolCalls(call("call-1", "run_certified_query", "{\"question\":\"本期准确率\"}")),
                toolCalls(call("call-2", "respond",
                        "{\"kind\":\"not_found\",\"conclusion\":\"指标查询暂不可用，请稍后重试。\"}")));

        Map<String, Object> answer = agent.ask(
                prepared("本期准确率", null, null), null);

        assertEquals("not_found", answer.get("kind"));
        assertEquals("指标查询暂不可用，请稍后重试。", answer.get("conclusion"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> errors = (List<Map<String, Object>>) answer.get("toolErrors");
        assertEquals("TOOL_REJECTED", errors.get(0).get("code"));
    }

    @Test
    void finalPreviewBecomesExploratoryAndClearsRows() {
        String sql = "select count(*) from dwd.mrp_plan";
        when(explore.preview(sql)).thenReturn(previewResult(sql));
        when(llm.chat(anyList(), anyList())).thenReturn(toolCalls(call(
                "call-1", "run_readonly_sql",
                "{\"sql\":\"" + sql + "\",\"final\":true}")));

        Map<String, Object> answer = agent.ask(
                prepared("计划有多少条", null, null), null);

        assertEquals("exploratory", answer.get("kind"));
        assertEquals(sql, answer.get("sql"));
        assertEquals("preview-1", answer.get("previewId"));
        assertEquals(true, answer.get("needsSqlConfirm"));
        assertEquals(true, answer.get("matched"));
        assertEquals(false, answer.get("certified"));
        assertEquals(List.of(), answer.get("rows"));
        assertEquals(List.of(), answer.get("columns"));
        assertEquals(0, answer.get("rowCount"));
        verify(llm, times(1)).chat(anyList(), anyList());
    }

    @Test
    void nonFinalPreviewFollowedByPlainTextIsUnresolvedWithoutSql() {
        when(explore.preview("select 1")).thenReturn(previewResult("select 1"));
        when(llm.chat(anyList(), anyList())).thenReturn(
                toolCalls(call("call-1", "run_readonly_sql",
                        "{\"sql\":\"select 1\",\"final\":false}")),
                new AskLlmClient.ChatResult("我先看看这个结果", List.of(), null));

        Map<String, Object> answer = agent.ask(
                prepared("计划有多少条", null, null), null);

        assertEquals("unresolved", answer.get("kind"));
        assertNull(answer.get("sql"));
        assertFalse(Boolean.TRUE.equals(answer.get("needsSqlConfirm")));
        verify(explore).preview("select 1");
        verify(llm, times(2)).chat(anyList(), anyList());
    }

    @Test
    void selectedTableRejectsSqlReferencingAnotherTable() {
        when(llm.chat(anyList(), anyList())).thenReturn(
                toolCalls(call("call-1", "run_readonly_sql",
                        "{\"sql\":\"select count(*) from dwd.other_table\",\"final\":true}")),
                toolCalls(call("call-2", "respond",
                        "{\"kind\":\"not_found\",\"conclusion\":\"只能查询所选表\"}")));
        Map<String, Object> selected = Map.of("schema", "dwd", "name", "mrp_plan");

        Map<String, Object> answer = agent.ask(
                prepared("计划有多少条", null, selected), null);

        assertEquals("not_found", answer.get("kind"));
        assertEquals(selected, answer.get("selectedTable"));
        verify(explore, never()).preview(anyString());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> errors = (List<Map<String, Object>>) answer.get("toolErrors");
        assertEquals("SELECTED_TABLE_MISMATCH", errors.get(0).get("code"));
    }

    @Test
    void sqlOnSelectedTableIsAllowed() {
        String sql = "select count(*) from dwd.mrp_plan where tenant_id = '100008'";
        when(explore.preview(sql)).thenReturn(previewResult(sql));
        when(llm.chat(anyList(), anyList())).thenReturn(toolCalls(call(
                "call-1", "run_readonly_sql",
                "{\"sql\":\"" + sql + "\",\"final\":true}")));

        Map<String, Object> answer = agent.ask(
                prepared("计划有多少条", null, Map.of("schema", "dwd", "name", "mrp_plan")), null);

        assertEquals("exploratory", answer.get("kind"));
        assertEquals(sql, answer.get("sql"));
        verify(explore).preview(sql);
    }

    @Test
    void maxStepsStopsLoopAndFallsBackToClarification() {
        when(explore.preview("select 1")).thenReturn(previewResult("select 1"));
        when(llm.chat(anyList(), anyList())).thenReturn(toolCalls(call(
                "call-1", "run_readonly_sql",
                "{\"sql\":\"select 1\",\"final\":false}")));
        AskAgent limited = new AskAgent(askData, explore, semantic, llm,
                new AskMetrics(), mapper, 2, 120_000L);

        Map<String, Object> answer = limited.ask(
                prepared("计划有多少条", null, null), null);

        assertEquals("clarification", answer.get("kind"));
        assertEquals(true, answer.get("needsClarification"));
        assertEquals(List.of("统计对象", "时间范围", "过滤条件", "分组维度"), answer.get("missingFields"));
        assertTrue(String.valueOf(answer.get("conclusion")).contains("请补充或确认"));
        verify(llm, times(2)).chat(anyList(), anyList());
    }

    @Test
    void maxStepsRecoversWithFinalRespondOnlyCall() {
        when(explore.preview("select 1")).thenReturn(previewResult("select 1"));
        when(llm.chat(anyList(), anyList())).thenReturn(toolCalls(call(
                "call-1", "run_readonly_sql",
                "{\"sql\":\"select 1\",\"final\":false}")));
        when(llm.chat(anyList(), anyList(), eq("required"))).thenReturn(toolCalls(call(
                "call-final", "respond",
                "{\"kind\":\"general\",\"conclusion\":\"供需匹配详情是 APS 工作台的供需匹配明细页，核心表 pe_material_pegging。\"}")));
        AskAgent limited = new AskAgent(askData, explore, semantic, llm,
                new AskMetrics(), mapper, 2, 120_000L);

        Map<String, Object> answer = limited.ask(
                prepared("供需匹配详情", null, null), null);

        assertEquals("general", answer.get("kind"));
        assertTrue(String.valueOf(answer.get("conclusion")).contains("pe_material_pegging"));
        verify(llm, times(2)).chat(anyList(), anyList());
        verify(llm).chat(anyList(), anyList(), eq("required"));
    }

    @Test
    void workbenchQueryRowsAreShownWithFinalResponse() {
        Map<String, Object> workbench = new LinkedHashMap<>();
        workbench.put("kind", "workbench_query");
        workbench.put("matched", true);
        workbench.put("certified", false);
        workbench.put("columns", List.of("供应类型", "行数"));
        workbench.put("rows", List.of(Map.of("供应类型", "PUR", "行数", 3)));
        workbench.put("rowCount", 1);
        workbench.put("sql", "select 'PUR' as supply_type, 3 as rows_");
        workbench.put("conclusion", "已查询 APS 工作台数据，返回 1 行。");
        when(explore.queryWorkbench(anyString(), anyMap())).thenReturn(workbench);
        when(llm.chat(anyList(), anyList())).thenReturn(
                toolCalls(call("call-1", "run_workbench_sql", "{\"sql\":\"select 1\"}")),
                toolCalls(call("call-2", "respond",
                        "{\"kind\":\"general\",\"conclusion\":\"最新批次 LY_MRP 202612210000070 的匹配概览如下。\"}")));

        Map<String, Object> answer = agent.ask(
                prepared("供需匹配详情", null, null), null);

        assertEquals("workbench_query", answer.get("kind"));
        assertEquals(true, answer.get("matched"));
        assertEquals(List.of("供应类型", "行数"), answer.get("columns"));
        assertEquals(1, answer.get("rowCount"));
        assertTrue(String.valueOf(answer.get("conclusion")).contains("LY_MRP"));
        verify(explore).queryWorkbench(anyString(), anyMap());
    }

    @Test
    void llmInfrastructureFailureIsThrownForDeterministicFallback() {
        when(llm.chat(anyList(), anyList())).thenThrow(
                new AskLlmClient.LlmCallException("模型超时", 0, true));
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> agent.ask(prepared("本期准确率", null, null), null));
        assertTrue(error.getMessage().contains("问数模型调用失败"));
    }

    @Test
    void unmatchedCertifiedResultCanContinueToExploratoryPreview() {
        Map<String, Object> miss = new LinkedHashMap<>();
        miss.put("matched", false);
        miss.put("kind", "unresolved");
        miss.put("semanticVersion", "3.0.7");
        when(askData.queryPublished(eq("计划有多少条"), any(), eq("3.0.7"))).thenReturn(miss);
        String sql = "select count(*) from dwd.mrp_plan";
        when(explore.preview(sql)).thenReturn(previewResult(sql));
        when(llm.chat(anyList(), anyList())).thenReturn(
                toolCalls(call("call-1", "run_certified_query", "{\"question\":\"计划有多少条\"}")),
                toolCalls(call("call-2", "run_readonly_sql",
                        "{\"sql\":\"" + sql + "\",\"final\":true}")));

        Map<String, Object> answer = agent.ask(
                prepared("计划有多少条", null, null), null);

        assertEquals("exploratory", answer.get("kind"));
        assertEquals(sql, answer.get("sql"));
        verify(askData).queryPublished("计划有多少条", null, "3.0.7");
        verify(llm, times(2)).chat(anyList(), anyList());
    }

    @Test
    void nonTerminalToolResultIsFedBackToNextModelCall() {
        Map<String, Object> metric = new LinkedHashMap<>();
        metric.put("id", "mrp_accuracy");
        metric.put("semanticVersion", "3.0.7");
        when(semantic.publishedMetric("mrp_accuracy", "3.0.7")).thenReturn(metric);
        when(askData.queryPublished(eq("本期准确率"), any(), eq("3.0.7")))
                .thenReturn(certifiedResult("q-3"));
        when(llm.chat(anyList(), anyList())).thenReturn(
                toolCalls(call("call-1", "get_published_metric", "{\"metric_id\":\"mrp_accuracy\"}")),
                toolCalls(call("call-2", "run_certified_query", "{\"question\":\"本期准确率\"}")));

        Map<String, Object> answer = agent.ask(prepared("本期准确率", null, null), null);

        assertEquals("certified", answer.get("kind"));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Map<String, Object>>> captor = ArgumentCaptor.forClass(List.class);
        verify(llm, times(2)).chat(captor.capture(), anyList());
        List<Map<String, Object>> secondMessages = captor.getAllValues().get(1);
        Map<String, Object> toolMessage = secondMessages.get(secondMessages.size() - 1);
        assertEquals("tool", toolMessage.get("role"));
        assertEquals("call-1", toolMessage.get("tool_call_id"));
        assertTrue(String.valueOf(toolMessage.get("content")).contains("mrp_accuracy"));
        verify(semantic).publishedMetric("mrp_accuracy", "3.0.7");
    }

    @Test
    void publishedMetricPreflightSkipsModelAndReturnsCertifiedAnswer() {
        Map<String, Object> compiled = new LinkedHashMap<>();
        compiled.put("matched", true);
        compiled.put("sql", "select 1");
        compiled.put("semanticVersion", "3.0.7");
        when(askData.compilePublished("本期准确率", null, "3.0.7")).thenReturn(compiled);
        when(askData.queryPublished("本期准确率", null, "3.0.7"))
                .thenReturn(certifiedResult("q-preflight"));

        Map<String, Object> answer = agent.ask(
                prepared("本期准确率", null, null), null);

        assertEquals("certified", answer.get("kind"));
        assertEquals("q-preflight", answer.get("queryId"));
        assertEquals("java-agent", answer.get("runtime"));
        verify(llm, never()).chat(anyList(), anyList());
    }

    @Test
    void selectedTableSkipsPublishedMetricPreflight() {
        String sql = "select count(*) from dwd.mrp_plan where tenant_id = '100008'";
        Map<String, Object> compiled = new LinkedHashMap<>();
        compiled.put("matched", true);
        when(askData.compilePublished(anyString(), any(), eq("3.0.7"))).thenReturn(compiled);
        when(explore.preview(sql)).thenReturn(previewResult(sql));
        when(llm.chat(anyList(), anyList())).thenReturn(toolCalls(call(
                "call-1", "run_readonly_sql",
                "{\"sql\":\"" + sql + "\",\"final\":true}")));

        Map<String, Object> answer = agent.ask(
                prepared("计划有多少条", null, Map.of("schema", "dwd", "name", "mrp_plan")), null);

        assertEquals("exploratory", answer.get("kind"));
        verify(askData, never()).compilePublished(anyString(), any(), anyString());
        verify(llm, times(1)).chat(anyList(), anyList());
    }

    @Test
    void exactPublishedSampleLocksMetricAndSkipsModel() {
        SemanticCatalog.Metric metric = mock(SemanticCatalog.Metric.class);
        when(metric.id()).thenReturn("sales_order");
        when(metric.sampleQuestions()).thenReturn(List.of("各订单类型的订单数"));
        when(metric.examples()).thenReturn(List.of());
        when(view.metrics()).thenReturn(List.of(metric));
        Map<String, Object> compiled = new LinkedHashMap<>();
        compiled.put("matched", true);
        compiled.put("semanticVersion", "3.0.7");
        when(askData.compilePublished("各订单类型的订单数", "sales_order", "3.0.7"))
                .thenReturn(compiled);
        Map<String, Object> certified = certifiedResult("q-sales");
        certified.put("metricId", "sales_order");
        when(askData.queryPublished("各订单类型的订单数", "sales_order", "3.0.7"))
                .thenReturn(certified);

        Map<String, Object> answer = agent.ask(
                prepared("各订单类型的订单数", null, null), null);

        assertEquals("certified", answer.get("kind"));
        assertEquals("sales_order", answer.get("metricId"));
        assertEquals("q-sales", answer.get("queryId"));
        verify(askData).compilePublished("各订单类型的订单数", "sales_order", "3.0.7");
        verify(askData).queryPublished("各订单类型的订单数", "sales_order", "3.0.7");
        verify(llm, never()).chat(anyList(), anyList());
    }
}
