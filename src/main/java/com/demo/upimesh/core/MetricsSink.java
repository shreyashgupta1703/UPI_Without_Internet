package com.demo.upimesh.core;

/** Destination for application metrics (Micrometer/Prometheus in production). Keeps business code vendor-neutral. */
public interface MetricsSink {
    void increment(String name);
    void latency(String name, long millis);
}
