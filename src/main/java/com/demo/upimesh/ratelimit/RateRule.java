package com.demo.upimesh.ratelimit;

import java.time.Duration;

/** A named limit: at most maxRequests per window. The name namespaces the counter keys. */
public record RateRule(String name, int maxRequests, Duration window) {
    public RateRule {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("name required");
        if (maxRequests <= 0) throw new IllegalArgumentException("maxRequests must be > 0");
        if (window == null || window.isZero() || window.isNegative()) throw new IllegalArgumentException("window must be > 0");
    }
}
