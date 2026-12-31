package com.reportstudio.ask;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.reportstudio.observability.AskMetrics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JavaAskAgentSkillTest {
    @TempDir
    Path tempDir;

    private final ObjectMapper mapper = new ObjectMapper();
    private AskDataService askData;
    private AskExploreService explore;
    private SemanticAdminService semantic;
    private AskLlmClient llm;
    private SemanticCatalog view;
    private AskAgent agent;
    private AskWikiService wiki;

    @BeforeEach
    void setUp() throws Exception {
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
        Map<String, Object> catalog = new LinkedHashMap<>();
        catalog.put("semanticVersion", "3.0.7");
        catalog.put("metrics", List.of());
        when(semantic.publishedCatalogForAgent("3.0.7")).thenReturn(catalog);

        Path skillDir = tempDir.resolve("aps-plan-ask");
        Files.createDirectories(skillDir.resolve("references"));
        Files.writeString(skillDir.resolve("SKILL.md"), """
                ---
                name: aps-plan-ask
                description: "APS 测试 skill"
                metadata:
                  triggers:
                    - MFP
                ---
                # APS 测试指令

                SKILL_BODY_MARKER。按测试规则回答。
                """, StandardCharsets.UTF_8);
        Files.writeString(skillDir.resolve("references/01-rules.md"), "REFERENCE_MARKER", StandardCharsets.UTF_8);

        AskSkillRegistry registry = new AskSkillRegistry(List.of(tempDir), Set.of("aps-plan-ask"));
        Path wikiRoot = tempDir.resolve("wiki");
        Files.createDirectories(wikiRoot.resolve("engine"));
        Files.writeString(wikiRoot.resolve("engine/wiki-test.md"), """
                # 供需平衡测试

                ## 结论

                供需平衡为负表示该时段存在缺口，不能把负数直接相加。
                """, StandardCharsets.UTF_8);
        wiki = new AskWikiService(List.of(new AskWikiService.WikiRoot("aps", wikiRoot)));
        agent = new AskAgent(askData, explore, semantic, llm,
                new AskMetrics(), mapper, 8, 120_000L, registry, wiki);
    }

    @AfterEach
    void tearDown() {
        AskQueryContext.clear();
    }

    private AskConversationService.Prepared prepared(String question) {
        return new AskConversationService.Prepared(
                "conv-1", question, question, "3.0.7", List.of(),
                null, null, null, 2L, "100008");
    }

    private static AskLlmClient.ChatResult toolCalls(AskLlmClient.ToolCall... calls) {
        return new AskLlmClient.ChatResult("", List.of(calls), null);
    }

    private static AskLlmClient.ToolCall call(String id, String name, String arguments) {
        return new AskLlmClient.ToolCall(id, name, arguments);
    }

    @Test
    void matchingSkillIsAutoLoadedAndReferenceCanBeRead() {
        when(llm.chat(anyList(), anyList())).thenReturn(
                toolCalls(call("call-1", "read_skill_reference", "{\"path\":\"01-rules.md\"}")),
                toolCalls(call("call-2", "respond",
                        "{\"kind\":\"general\",\"conclusion\":\"测试结论\"}")));

        Map<String, Object> answer = agent.ask(prepared("MFP_OPT_CAP_ALLOCATION_FLAG 是做什么的"), null);

        assertEquals("general", answer.get("kind"));
        assertEquals("测试结论", answer.get("conclusion"));
        assertEquals(List.of("aps-plan-ask"), answer.get("skills"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Map<String, Object>>> messagesCaptor = ArgumentCaptor.forClass(List.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Map<String, Object>>> toolsCaptor = ArgumentCaptor.forClass(List.class);
        verify(llm, times(2)).chat(messagesCaptor.capture(), toolsCaptor.capture());
        List<Map<String, Object>> firstMessages = messagesCaptor.getAllValues().get(0);
        String systemPrompt = String.valueOf(firstMessages.get(0).get("content"));
        assertTrue(systemPrompt.contains("SKILL_BODY_MARKER"));
        assertTrue(systemPrompt.contains("本次已自动加载"));
        assertTrue(systemPrompt.contains("read_skill_reference"));
        String userPrompt = String.valueOf(firstMessages.get(1).get("content"));
        assertTrue(userPrompt.contains("本次已自动加载 skill：aps-plan-ask"));
        assertFalse(userPrompt.contains("SKILL_BODY_MARKER"));

        List<String> toolNames = toolsCaptor.getAllValues().get(0).stream().map(JavaAskAgentSkillTest::toolName).toList();
        assertTrue(toolNames.contains("load_skill"));
        assertTrue(toolNames.contains("read_skill_reference"));
        assertTrue(toolNames.contains("search_knowledge"));
        assertTrue(toolNames.contains("read_knowledge"));

        List<Map<String, Object>> secondMessages = messagesCaptor.getAllValues().get(1);
        Map<String, Object> toolMessage = secondMessages.get(secondMessages.size() - 1);
        assertEquals("tool", toolMessage.get("role"));
        assertTrue(String.valueOf(toolMessage.get("content")).contains("REFERENCE_MARKER"));
        assertFalse(answer.containsKey("toolErrors"));
    }

    @Test
    void modelCanLoadSkillOnDemandWhenNoTriggerMatched() {
        when(llm.chat(anyList(), anyList())).thenReturn(
                toolCalls(call("call-1", "load_skill", "{\"name\":\"aps-plan-ask\"}")),
                toolCalls(call("call-2", "respond",
                        "{\"kind\":\"general\",\"conclusion\":\"按 skill 回答\"}")));

        Map<String, Object> answer = agent.ask(prepared("这里有什么业务规则"), null);

        assertEquals("general", answer.get("kind"));
        assertEquals("按 skill 回答", answer.get("conclusion"));
        assertEquals(List.of("aps-plan-ask"), answer.get("skills"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Map<String, Object>>> messagesCaptor = ArgumentCaptor.forClass(List.class);
        verify(llm, times(2)).chat(messagesCaptor.capture(), anyList());
        String systemPrompt = String.valueOf(messagesCaptor.getAllValues().get(0).get(0).get("content"));
        assertFalse(systemPrompt.contains("SKILL_BODY_MARKER"));
        assertTrue(systemPrompt.contains("### 可用 skill"));
        List<Map<String, Object>> secondMessages = messagesCaptor.getAllValues().get(1);
        String toolResult = String.valueOf(secondMessages.get(secondMessages.size() - 1).get("content"));
        assertTrue(toolResult.contains("SKILL_BODY_MARKER"));
        assertTrue(toolResult.contains("references/01-rules.md"));
    }

    @Test
    void invalidSkillReferenceIsRejectedAndFedBackToModel() {
        when(llm.chat(anyList(), anyList())).thenReturn(
                toolCalls(call("call-1", "read_skill_reference", "{\"path\":\"../SKILL.md\"}")),
                toolCalls(call("call-2", "respond",
                        "{\"kind\":\"general\",\"conclusion\":\"无法读取该参考文件\"}")));

        Map<String, Object> answer = agent.ask(prepared("MFP 问题"), null);

        assertEquals("general", answer.get("kind"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> errors = (List<Map<String, Object>>) answer.get("toolErrors");
        assertEquals("SKILL_REFERENCE_NOT_FOUND", errors.get(0).get("code"));
    }

    @Test
    void skillExplanationSkipsCertifiedMetricPreflight() {
        Map<String, Object> compiled = new LinkedHashMap<>();
        compiled.put("matched", true);
        when(askData.compilePublished(anyString(), any(), eq("3.0.7"))).thenReturn(compiled);
        when(llm.chat(anyList(), anyList())).thenReturn(
                toolCalls(call("call-1", "respond",
                        "{\"kind\":\"general\",\"conclusion\":\"按 skill 解释，不执行取数\"}")));

        Map<String, Object> answer = agent.ask(prepared("为什么 MFP 工序记录不能证明产能优化？"), null);

        assertEquals("general", answer.get("kind"));
        assertEquals(List.of("aps-plan-ask"), answer.get("skills"));
        verify(askData, never()).compilePublished(anyString(), any(), anyString());
        verify(askData, never()).queryPublished(anyString(), any(), anyString());
    }

    @Test
    void reportKnowledgeToolsReplaceExplorationTools() {
        when(llm.chat(anyList(), anyList())).thenReturn(
                toolCalls(call("call-1", "respond",
                        "{\"kind\":\"general\",\"conclusion\":\"按报表知识回答\"}")));

        agent.ask(prepared("MFP 报表问题"), null);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Map<String, Object>>> toolsCaptor = ArgumentCaptor.forClass(List.class);
        verify(llm).chat(anyList(), toolsCaptor.capture());
        List<String> toolNames = toolsCaptor.getValue().stream().map(JavaAskAgentSkillTest::toolName).toList();
        assertTrue(toolNames.contains("run_report_sql"));
        assertTrue(toolNames.contains("run_workbench_sql"));
        assertFalse(toolNames.contains("search_ask_tables"));
        assertFalse(toolNames.contains("describe_ask_table"));
        assertFalse(toolNames.contains("run_readonly_sql"));
    }

    @Test
    void reportSqlExecutesDirectlyAndKeepsRowsWithoutConfirmation() {
        String sql = "select supply_unit_code as factory, count(*) as open from themetis_erp.erp_production_order "
                + "where tenant_id = 100008 group by supply_unit_code limit 10";
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("kind", "report_query");
        result.put("queryId", "q-report");
        result.put("sql", sql);
        result.put("columns", List.of("factory", "open"));
        result.put("rows", List.of(Map.of("factory", "F1", "open", 2)));
        result.put("rowCount", 1);
        result.put("semanticVersion", "3.0.7");
        result.put("tenantId", "100008");
        result.put("datasourceId", 2L);
        result.put("conclusion", "已按已收录的运营报表知识执行只读查询，返回 1 行。");
        when(explore.queryReport(sql, Map.of())).thenReturn(result);
        when(llm.chat(anyList(), anyList())).thenReturn(
                toolCalls(call("call-1", "run_report_sql", "{\"sql\":\"" + sql.replace("\"", "\\\"") + "\"}")));

        Map<String, Object> answer = agent.ask(prepared("MFP 按工厂统计未完工工单"), null);

        assertEquals("report_query", answer.get("kind"));
        assertEquals(false, Boolean.TRUE.equals(answer.get("needsSqlConfirm")));
        assertEquals(result.get("rows"), answer.get("rows"));
        assertEquals(List.of("aps-plan-ask"), answer.get("skills"));
        verify(explore).queryReport(sql, Map.of());
    }

    @Test
    void reportSqlIsRejectedWithoutActiveReportSkill() {
        AskAgent noSkill = new AskAgent(askData, explore, semantic, llm,
                new AskMetrics(), mapper, 8, 120_000L, AskSkillRegistry.disabled());
        when(llm.chat(anyList(), anyList())).thenReturn(
                toolCalls(call("call-1", "run_report_sql", "{\"sql\":\"select 1\"}")),
                toolCalls(call("call-2", "respond",
                        "{\"kind\":\"not_found\",\"conclusion\":\"当前知识未覆盖\"}")));

        Map<String, Object> answer = noSkill.ask(
                prepared("请按知识统计未完工工单"), null);

        assertEquals("not_found", answer.get("kind"));
        verify(explore, never()).queryReport(anyString(), any());
    }

    @Test
    void knowledgeToolsSearchReadAndReturnSources() {
        when(llm.chat(anyList(), anyList())).thenReturn(
                toolCalls(call("call-1", "search_knowledge",
                        "{\"query\":\"供需平衡为负\",\"scope\":\"aps\"}")),
                toolCalls(call("call-2", "read_knowledge",
                        "{\"id\":\"aps/engine/wiki-test.md#1\"}")),
                toolCalls(call("call-3", "respond",
                        "{\"kind\":\"general\",\"conclusion\":\"负平衡表示该时段存在缺口。\"}")));

        Map<String, Object> answer = agent.ask(prepared("MFP 供需平衡为负是什么意思？"), null);

        assertEquals("general", answer.get("kind"));
        assertEquals("负平衡表示该时段存在缺口。", answer.get("conclusion"));
        assertEquals(List.of("aps-plan-ask"), answer.get("skills"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> sources = (List<Map<String, Object>>) answer.get("knowledgeSources");
        assertEquals(1, sources.size());
        assertEquals("aps/engine/wiki-test.md#1", sources.get(0).get("id"));
        assertTrue(String.valueOf(sources.get(0).get("path")).contains("wiki-test.md"));
        verify(llm, times(3)).chat(anyList(), anyList());
        verify(explore, never()).preview(anyString());
    }

    private static String toolName(Object tool) {
        if (tool instanceof Map<?, ?> map && map.get("function") instanceof Map<?, ?> function) {
            return String.valueOf(function.get("name"));
        }
        return "";
    }
}
