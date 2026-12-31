package com.reportstudio.web;

import com.reportstudio.observability.RequestContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.Map;
import java.util.NoSuchElementException;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ApiExceptionHandlerTest {
    @AfterEach
    void clear() {
        RequestContext.clear();
    }

    @Test
    void includesErrorContractAndRequestIdForBadRequest() {
        RequestContext.set("req-err");
        ResponseEntity<Map<String, Object>> response = new ApiExceptionHandler()
                .badRequest(new IllegalArgumentException("bad input"));

        assertEquals(400, response.getStatusCode().value());
        assertEquals("INVALID_REQUEST", response.getBody().get("errorCode"));
        assertEquals(false, response.getBody().get("retryable"));
        assertEquals("req-err", response.getBody().get("requestId"));
        assertEquals("bad input", response.getBody().get("message"));
    }

    @Test
    void mapsNotFoundAndIncludesRequestId() {
        RequestContext.set("req-not-found");
        ResponseEntity<Map<String, Object>> response = new ApiExceptionHandler()
                .notFound(new NoSuchElementException("missing"));

        assertEquals(404, response.getStatusCode().value());
        assertEquals("NOT_FOUND", response.getBody().get("errorCode"));
        assertEquals("req-not-found", response.getBody().get("requestId"));
    }
}
