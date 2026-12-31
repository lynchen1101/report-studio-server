package com.reportstudio.observability;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

@Component
public class AskMetrics {
    private final ConcurrentHashMap<String, LongAdder> counters = new ConcurrentHashMap<>();

    public void increment(String name) {
        add(name, 1);
    }

    public void add(String name, long value) {
        counters.computeIfAbsent(name, key -> new LongAdder()).add(value);
    }

    public void recordDuration(String name, long millis) {
        increment(name + ".count");
        add(name + ".totalMs", Math.max(0, millis));
    }

    public Map<String, Long> snapshot() {
        Map<String, Long> out = new TreeMap<>();
        counters.forEach((name, value) -> out.put(name, value.sum()));
        return out;
    }
}
