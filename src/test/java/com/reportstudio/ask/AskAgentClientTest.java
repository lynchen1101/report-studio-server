package com.reportstudio.ask;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AskAgentClientTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void parsesStructuredAgentError() {
        AskAgentClient.AgentCallException error = AskAgentClient.errorFromResponse(
                503,
                "{\"detail\":\"Report Studio 不可用\",\"errorCode\":\"STUDIO_UNAVAILABLE\","
                        + "\"retryable\":true,\"requestId\":\"req-1\"}",
                mapper
        );
        assertEquals(503, error.status());
        assertEquals("STUDIO_UNAVAILABLE", error.errorCode());
        assertTrue(error.retryable());
        assertEquals("req-1", error.requestId());
        assertTrue(error.getMessage().contains("STUDIO_UNAVAILABLE"));
        assertTrue(error.getMessage().contains("Report Studio 不可用"));
    }

    @Test
    void parsesMessageAndHandlesNonJsonBody() {
        AskAgentClient.AgentCallException fromMessage = AskAgentClient.errorFromResponse(
                422,
                "{\"message\":\"请求格式不正确\",\"errorCode\":\"INVALID_REQUEST\"}",
                mapper
        );
        assertEquals("INVALID_REQUEST", fromMessage.errorCode());
        assertFalse(fromMessage.retryable());
        assertEquals("", fromMessage.requestId());
        assertTrue(fromMessage.getMessage().contains("请求格式不正确"));

        AskAgentClient.AgentCallException plain = AskAgentClient.errorFromResponse(502, "bad gateway", mapper);
        assertEquals(502, plain.status());
        assertEquals("", plain.errorCode());
        assertEquals("问数 Agent 返回 502", plain.getMessage());
    }
}
