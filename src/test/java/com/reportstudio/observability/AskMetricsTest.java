package com.reportstudio.observability;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AskMetricsTest {
    @Test
    void recordsCountersAndDurations() {
        AskMetrics metrics = new AskMetrics();
        metrics.increment("ask.requests");
        metrics.add("ask.requests", 2);
        metrics.recordDuration("ask.duration", 50);

        assertEquals(3L, metrics.snapshot().get("ask.requests"));
        assertEquals(1L, metrics.snapshot().get("ask.duration.count"));
        assertEquals(50L, metrics.snapshot().get("ask.duration.totalMs"));
    }
}
