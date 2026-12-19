package com.demo.upimesh.ratelimit;

import java.time.Clock;
import java.time.Duration;

/**
 * Redis is an optimisation for SHARING limits, not a dependency of payments. If it is slow or down:
 *
 *  - the request is NOT failed (fail-open with respect to Redis) and NOT let through unprotected:
 *    it is limited by the local in-memory limiter instead (so each instance still enforces the limit
 *    for its own traffic; during an outage the effective cluster-wide limit is N x the configured one);
 *  - a circuit breaker stops calling Redis for `cooldown`, so a dead Redis does not add a timeout to every
 *    request; after the cooldown one request probes it again.
 */
public final class ResilientRateLimiter implements RateLimiter {

    private final RateLimiter primary;
    private final RateLimiter fallback;
    private final Clock clock;
    private final long cooldownMs;
    private final Runnable onFallback;
    private volatile long skipPrimaryUntilMs = 0;

    public ResilientRateLimiter(RateLimiter primary, RateLimiter fallback, Clock clock,
                                Duration cooldown, Runnable onFallback) {
        this.primary = primary;
        this.fallback = fallback;
        this.clock = clock;
        this.cooldownMs = cooldown.toMillis();
        this.onFallback = onFallback;
    }

    @Override
    public RateDecision tryAcquire(String key, RateRule rule) {
        if (clock.millis() >= skipPrimaryUntilMs) {
            try {
                return primary.tryAcquire(key, rule);
            } catch (RuntimeException e) {
                skipPrimaryUntilMs = clock.millis() + cooldownMs;
            }
        }
        onFallback.run();
        return fallback.tryAcquire(key, rule);
    }

    @Override
    public void housekeeping() {
        fallback.housekeeping();
    }
}
