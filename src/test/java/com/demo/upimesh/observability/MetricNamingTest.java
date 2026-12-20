package com.demo.upimesh.observability;

import com.demo.upimesh.core.MetricsSink;
import com.demo.upimesh.core.OpsMetrics;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MetricNamingTest {

    @Test
    void business_events_map_to_stable_prometheus_names_with_one_label() {
        assertEquals(new MetricNaming.Mapped("upi.payments", "outcome", "settled"), MetricNaming.counter("ingest.outcome.settled"));
        assertEquals(new MetricNaming.Mapped("upi.payments", "outcome", "duplicate_dropped"), MetricNaming.counter("ingest.outcome.duplicate_dropped"));
        assertEquals("upi.ingest.rejections", MetricNaming.counter("ingest.invalid.invalid_signature").metric());
        assertEquals("upi.idempotency.hits", MetricNaming.counter("ingest.duplicate_detected").metric());
        assertEquals("upi.replay.conflicts", MetricNaming.counter("replay.nonce_reuse_conflict").metric());
        assertEquals("upi.ratelimit.rejections", MetricNaming.counter("ratelimit.rejected.ingest").metric());
        assertEquals("ingest", MetricNaming.counter("ratelimit.rejected.ingest").tagValue());
        assertEquals("upi.outbox.events", MetricNaming.counter("outbox.published").metric());
        assertEquals("upi.consumer.events", MetricNaming.counter("consumer.duplicate").metric());
        assertEquals("upi.key.refresh", MetricNaming.counter("keys.refresh_failed").metric());
        assertEquals("upi.errors", MetricNaming.counter("audit.write_failed").metric());
        assertEquals("upi.events", MetricNaming.counter("something.new").metric(), "unknown names still get recorded");
    }

    @Test
    void label_values_are_sanitised_and_bounded() {
        MetricNaming.Mapped m = MetricNaming.counter("ingest.invalid.Bad Value!{}\"" + "x".repeat(100));
        assertTrue(m.tagValue().matches("[a-z0-9_.]+"));
        assertTrue(m.tagValue().length() <= 60);
    }

    @Test
    void http_latency_is_left_to_the_framework_and_ingest_latency_is_a_timer() {
        assertNull(MetricNaming.timer("http"));
        assertEquals("upi.ingest.latency", MetricNaming.timer("ingest").metric());
        assertNull(MetricNaming.timer("ingest").tagKey());
        assertEquals("upi.operation.latency", MetricNaming.timer("other").metric());
    }

    @Test
    void ops_metrics_forwards_to_the_sink_and_survives_a_failing_sink() {
        List<String> seen = new ArrayList<>();
        OpsMetrics metrics = new OpsMetrics();
        metrics.setSink(new MetricsSink() {
            @Override public void increment(String name) { seen.add("c:" + name); }
            @Override public void latency(String name, long ms) { seen.add("t:" + name + ":" + ms); }
        });
        metrics.increment("ingest.outcome.settled");
        metrics.observeLatency("ingest", 12);
        assertEquals(List.of("c:ingest.outcome.settled", "t:ingest:12"), seen);

        metrics.setSink(new MetricsSink() {
            @Override public void increment(String name) { throw new IllegalStateException("registry closed"); }
            @Override public void latency(String name, long ms) { throw new IllegalStateException("registry closed"); }
        });
        assertDoesNotThrow(() -> { metrics.increment("x"); metrics.observeLatency("y", 1); }, "a metrics outage must never break a payment");
        assertEquals(2L, metrics.snapshot().get("x") + 1, "the in-process counters still work");
    }
}
