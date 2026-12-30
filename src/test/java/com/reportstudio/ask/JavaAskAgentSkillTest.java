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
        agent = new AskAgent(askData, explore, semantic, llm,
                new AskMetrics(), mapper, 8, 120_000L, registry);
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

    private static String toolName(Object tool) {
        if (tool instanceof Map<?, ?> map && map.get("function") instanceof Map<?, ?> function) {
            return String.valueOf(function.get("name"));
        }
        return "";
    }
}
