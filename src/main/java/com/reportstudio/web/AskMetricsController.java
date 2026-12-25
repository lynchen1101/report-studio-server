package com.reportstudio.web;

import com.reportstudio.observability.AskMetrics;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/ask/metrics")
public class AskMetricsController {
    private final AskMetrics metrics;

    public AskMetricsController(AskMetrics metrics) {
        this.metrics = metrics;
    }

    @GetMapping
    public Map<String, Long> metrics() {
        return metrics.snapshot();
    }
}
