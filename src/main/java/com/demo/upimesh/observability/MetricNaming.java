package com.demo.upimesh.observability;

import java.util.Locale;

/**
 * Maps the internal event names used in business code ("ingest.outcome.settled") to Prometheus-friendly metric names
 * and ONE low-cardinality label. Every name comes from a code constant (never from user input), so the number of
 * time series is bounded.
 */
public final class MetricNaming {

    public record Mapped(String metric, String tagKey, String tagValue) {}

    private MetricNaming() {}

    public static Mapped counter(String name) {
        if (name.startsWith("ingest.outcome.")) return m("upi.payments", "outcome", name.substring("ingest.outcome.".length()));
        if (name.startsWith("ingest.invalid.")) return m("upi.ingest.rejections", "reason", name.substring("ingest.invalid.".length()));
        if (name.equals("ingest.duplicate_detected")) return m("upi.idempotency.hits", "kind", "duplicate");
        if (name.equals("replay.nonce_reuse_conflict")) return m("upi.replay.conflicts", "kind", "nonce_reuse");
        if (name.startsWith("ratelimit.rejected.")) return m("upi.ratelimit.rejections", "endpoint", name.substring("ratelimit.rejected.".length()));
        if (name.equals("redis.fallback_used")) return m("upi.redis.fallbacks", "component", "ratelimit");
        if (name.startsWith("outbox.")) return m("upi.outbox.events", "result", name.substring("outbox.".length()));
        if (name.startsWith("consumer.")) return m("upi.consumer.events", "result", name.substring("consumer.".length()));
        if (name.startsWith("keys.")) return m("upi.key.refresh", "result", name.substring("keys.".length()));
        if (name.equals("ingest.error") || name.equals("audit.write_failed")) return m("upi.errors", "type", name);
        if (name.equals("ingest.received")) return m("upi.ingest.requests", "kind", "received");
        return m("upi.events", "name", name);
    }

    /** @return the timer to use, or null when the framework already measures it (HTTP latency: http.server.requests) */
    public static Mapped timer(String name) {
        if (name.equals("http")) return null;
        if (name.equals("ingest")) return new Mapped("upi.ingest.latency", null, null);
        return m("upi.operation.latency", "operation", name);
    }

    private static Mapped m(String metric, String key, String value) {
        String v = value.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_.]", "_");
        return new Mapped(metric, key, v.length() > 60 ? v.substring(0, 60) : v);
    }
}
