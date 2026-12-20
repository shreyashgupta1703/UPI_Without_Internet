package com.demo.upimesh.observability;

import com.demo.upimesh.core.MetricsSink;
import io.micrometer.core.instrument.MeterRegistry;

import java.util.concurrent.TimeUnit;

/** Publishes application metrics to Micrometer, which Actuator exposes as Prometheus text at /actuator/prometheus. */
public class MicrometerMetricsSink implements MetricsSink {

    private final MeterRegistry registry;

    public MicrometerMetricsSink(MeterRegistry registry) {
        this.registry = registry;
    }

    @Override
    public void increment(String name) {
        MetricNaming.Mapped m = MetricNaming.counter(name);
        registry.counter(m.metric(), m.tagKey(), m.tagValue()).increment();
    }

    @Override
    public void latency(String name, long millis) {
        MetricNaming.Mapped m = MetricNaming.timer(name);
        if (m == null) return;
        if (m.tagKey() == null) registry.timer(m.metric()).record(millis, TimeUnit.MILLISECONDS);
        else registry.timer(m.metric(), m.tagKey(), m.tagValue()).record(millis, TimeUnit.MILLISECONDS);
    }
}
