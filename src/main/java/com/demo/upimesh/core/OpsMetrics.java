package com.demo.upimesh.core;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Tiny in-process counters/latency stats. Deliberately dependency-free; in
 * production, swap for Micrometer/Prometheus (documented as future work).
 * Metric names are fixed code constants - never user input - so cardinality is bounded.
 */
public final class OpsMetrics {

    private final Map<String, LongAdder> counters = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> maxima = new ConcurrentHashMap<>();

    public void increment(String name) {
        counters.computeIfAbsent(name, k -> new LongAdder()).increment();
    }

    public void observeLatency(String name, long millis) {
        counters.computeIfAbsent(name + ".count", k -> new LongAdder()).increment();
        counters.computeIfAbsent(name + ".totalMs", k -> new LongAdder()).add(millis);
        maxima.computeIfAbsent(name + ".maxMs", k -> new AtomicLong()).accumulateAndGet(millis, Math::max);
    }

    public Map<String, Long> snapshot() {
        Map<String, Long> out = new TreeMap<>();
        counters.forEach((k, v) -> out.put(k, v.sum()));
        maxima.forEach((k, v) -> out.put(k, v.get()));
        return out;
    }
}
