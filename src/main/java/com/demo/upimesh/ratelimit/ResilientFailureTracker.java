package com.demo.upimesh.ratelimit;

import java.time.Clock;
import java.time.Duration;

/** Same Redis-outage policy as ResilientRateLimiter, for lockout state. */
public final class ResilientFailureTracker implements FailureTracker {

    private final FailureTracker primary;
    private final FailureTracker fallback;
    private final Clock clock;
    private final long cooldownMs;
    private final Runnable onFallback;
    private volatile long skipPrimaryUntilMs = 0;

    public ResilientFailureTracker(FailureTracker primary, FailureTracker fallback, Clock clock,
                                   Duration cooldown, Runnable onFallback) {
        this.primary = primary;
        this.fallback = fallback;
        this.clock = clock;
        this.cooldownMs = cooldown.toMillis();
        this.onFallback = onFallback;
    }

    private boolean primaryAvailable() {
        return clock.millis() >= skipPrimaryUntilMs;
    }

    private void primaryFailed() {
        skipPrimaryUntilMs = clock.millis() + cooldownMs;
    }

    @Override
    public long retryAfterSeconds(String key) {
        if (primaryAvailable()) {
            try { return primary.retryAfterSeconds(key); } catch (RuntimeException e) { primaryFailed(); }
        }
        onFallback.run();
        return fallback.retryAfterSeconds(key);
    }

    @Override
    public void recordFailure(String key) {
        if (primaryAvailable()) {
            try { primary.recordFailure(key); return; } catch (RuntimeException e) { primaryFailed(); }
        }
        onFallback.run();
        fallback.recordFailure(key);
    }

    @Override
    public void recordSuccess(String key) {
        // clear both: whichever store holds the state must forget it
        fallback.recordSuccess(key);
        if (primaryAvailable()) {
            try { primary.recordSuccess(key); } catch (RuntimeException e) { primaryFailed(); }
        }
    }

    @Override
    public void evictIdle() {
        fallback.evictIdle();
    }
}
