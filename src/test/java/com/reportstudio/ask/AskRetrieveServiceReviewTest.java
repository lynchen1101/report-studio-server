package com.reportstudio.ask;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Map;
import java.util.NoSuchElementException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AskRetrieveServiceReviewTest {
    @Test
    void reviewsPendingExample() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.update(anyString(), eq(true), eq("ex-1"))).thenReturn(1);
        AskRetrieveService service = new AskRetrieveService(
                jdbc,
                mock(com.reportstudio.query.SchemaCatalogService.class),
                mock(SemanticAdminService.class),
                new ObjectMapper()
        );

        Map<String, Object> result = service.reviewExample("ex-1", true);

        assertEquals("ex-1", result.get("id"));
        assertEquals(true, result.get("reviewed"));
        verify(jdbc).update(anyString(), eq(true), eq("ex-1"));
    }

    @Test
    void rejectsUnknownExample() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.update(anyString(), eq(false), eq("missing"))).thenReturn(0);
        AskRetrieveService service = new AskRetrieveService(
                jdbc,
                mock(com.reportstudio.query.SchemaCatalogService.class),
                mock(SemanticAdminService.class),
                new ObjectMapper()
        );

        assertThrows(NoSuchElementException.class, () -> service.reviewExample("missing", false));
    }
}
