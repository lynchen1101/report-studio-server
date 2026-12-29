package com.reportstudio.ask;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AskEvalServiceTest {
    @Test
    void normalizeEngineUsesConfiguredFallbackAndRejectsUnknown() {
        assertEquals("python", AskEvalService.normalizeEngine(null, "python"));
        assertEquals("java", AskEvalService.normalizeEngine(null, "java"));
        assertEquals("java", AskEvalService.normalizeEngine(" JAVA ", "python"));
        assertEquals("java", AskEvalService.normalizeEngine("", "java"));
        assertThrows(IllegalArgumentException.class,
                () -> AskEvalService.normalizeEngine("deepagents", "python"));
    }

    @Test
    void expectKindSupportsAlternativeAcceptedKinds() {
        assertEquals(true, AskEvalService.matchesExpectKind("clarification|not_found", "clarification"));
        assertEquals(true, AskEvalService.matchesExpectKind("clarification|not_found", "not_found"));
        assertEquals(false, AskEvalService.matchesExpectKind("clarification|not_found", "general"));
        assertEquals(false, AskEvalService.matchesExpectKind("", "clarification"));
    }

    @Test
    void compareCasesReportsBothEnginesAndConsistency() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AskDataService askData = mock(AskDataService.class);
        AskAgentClient pythonAgent = mock(AskAgentClient.class);
        AskAgent javaAgent = mock(AskAgent.class);
        AskEvalService eval = new AskEvalService(
                jdbc, new ObjectMapper(), askData, pythonAgent, javaAgent,
                "python", mock(ThreadPoolTaskExecutor.class));
        when(pythonAgent.enabled()).thenReturn(true);
        when(javaAgent.enabled()).thenReturn(true);

        Map<String, Object> pythonAnswer = new LinkedHashMap<>();
        pythonAnswer.put("kind", "certified");
        pythonAnswer.put("runtime", "deep-agents");
        pythonAnswer.put("matched", true);
        pythonAnswer.put("certified", true);
        pythonAnswer.put("metricId", "mrp_accuracy");
        pythonAnswer.put("sql", "SELECT 1");
        pythonAnswer.put("queryId", "q-python");
        when(pythonAgent.ask("本期准确率", null)).thenReturn(pythonAnswer);

        Map<String, Object> javaAnswer = new LinkedHashMap<>();
        javaAnswer.put("kind", "certified");
        javaAnswer.put("runtime", "java-agent");
        javaAnswer.put("matched", true);
        javaAnswer.put("certified", true);
        javaAnswer.put("metricId", "mrp_accuracy");
        javaAnswer.put("sql", " select   1 ");
        javaAnswer.put("queryId", "q-java");
        when(javaAgent.ask(any(AskConversationService.Prepared.class), any())).thenReturn(javaAnswer);

        List<Map<String, Object>> cases = List.of(Map.of(
                "id", "case-1",
                "question", "本期准确率",
                "expectMetricId", "mrp_accuracy"));
        Map<String, Object> result = eval.compareCases(cases, "python", "java");

        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) result.get("summary");
        assertEquals("python", summary.get("engineA"));
        assertEquals("java", summary.get("engineB"));
        assertEquals(1, summary.get("total"));
        assertEquals(1, summary.get("passedA"));
        assertEquals(1, summary.get("passedB"));
        assertEquals(1, summary.get("bothPassed"));
        assertEquals(1, summary.get("sameKind"));
        assertEquals(1, summary.get("sameMetricId"));
        assertEquals(1, summary.get("sameSql"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> details = (List<Map<String, Object>>) result.get("cases");
        assertEquals(1, details.size());
        Map<String, Object> detail = details.get(0);
        assertNotNull(detail.get("python"));
        assertNotNull(detail.get("java"));
        assertEquals("java-agent", ((Map<?, ?>) detail.get("java")).get("runtime"));
        assertEquals("deep-agents", ((Map<?, ?>) detail.get("python")).get("runtime"));
        assertEquals(true, detail.get("sameKind"));
    }

    @Test
    void compareMarksMetricAndSqlDifferencesAndFailingEngine() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AskDataService askData = mock(AskDataService.class);
        AskAgentClient pythonAgent = mock(AskAgentClient.class);
        AskAgent javaAgent = mock(AskAgent.class);
        AskEvalService eval = new AskEvalService(
                jdbc, new ObjectMapper(), askData, pythonAgent, javaAgent,
                "python", mock(ThreadPoolTaskExecutor.class));
        when(pythonAgent.enabled()).thenReturn(true);
        when(javaAgent.enabled()).thenReturn(true);
        Map<String, Object> pythonAnswer = new LinkedHashMap<>();
        pythonAnswer.put("kind", "certified");
        pythonAnswer.put("matched", true);
        pythonAnswer.put("certified", true);
        pythonAnswer.put("metricId", "mrp_accuracy");
        pythonAnswer.put("sql", "select a");
        when(pythonAgent.ask("问题", null)).thenReturn(pythonAnswer);
        Map<String, Object> javaAnswer = new LinkedHashMap<>();
        javaAnswer.put("kind", "unresolved");
        javaAnswer.put("matched", false);
        javaAnswer.put("certified", false);
        javaAnswer.put("metricId", "");
        javaAnswer.put("runtime", "java-agent");
        when(javaAgent.ask(any(AskConversationService.Prepared.class), any())).thenReturn(javaAnswer);

        Map<String, Object> result = eval.compareCases(
                List.of(Map.of("id", "case-2", "question", "问题", "expectMetricId", "mrp_accuracy")),
                "python", "java");

        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) result.get("summary");
        assertEquals(1, summary.get("passedA"));
        assertEquals(0, summary.get("passedB"));
        assertEquals(0, summary.get("bothPassed"));
        assertEquals(0, summary.get("sameKind"));
        assertEquals(0, summary.get("sameMetricId"));
        assertEquals(0, summary.get("sameSql"));
        assertThrows(IllegalArgumentException.class, () -> eval.compare("java", "java"));
    }

    @Test
    void expectKindCasesAcceptNonDataAnswersWithoutMetricHit() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AskDataService askData = mock(AskDataService.class);
        AskAgentClient pythonAgent = mock(AskAgentClient.class);
        AskAgent javaAgent = mock(AskAgent.class);
        AskEvalService eval = new AskEvalService(
                jdbc, new ObjectMapper(), askData, pythonAgent, javaAgent,
                "python", mock(ThreadPoolTaskExecutor.class));
        when(pythonAgent.enabled()).thenReturn(true);
        when(javaAgent.enabled()).thenReturn(true);
        Map<String, Object> capability = new LinkedHashMap<>();
        capability.put("kind", "capability");
        capability.put("matched", false);
        capability.put("certified", false);
        when(pythonAgent.ask("你能做什么？", null)).thenReturn(capability);
        when(javaAgent.ask(any(AskConversationService.Prepared.class), any()))
                .thenReturn(new LinkedHashMap<>(capability));

        Map<String, Object> result = eval.compareCases(List.of(Map.of(
                "id", "kind-capability-1",
                "question", "你能做什么？",
                "expectMetricId", "",
                "expectKind", "capability")), "python", "java");

        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) result.get("summary");
        assertEquals(1, summary.get("passedA"));
        assertEquals(1, summary.get("passedB"));
        assertEquals(1, summary.get("sameKind"));
    }
}
