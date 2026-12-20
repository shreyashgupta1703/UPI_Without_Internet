package com.demo.upimesh.ratelimit;

import java.time.Clock;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Fixed-window counter held in process memory. NOT distributed (see RateLimiter).
 *
 * Atomicity: each decision runs inside ConcurrentHashMap.compute, which is
 * atomic per key, so N concurrent callers can never exceed the limit.
 * Known trade-off of fixed windows: up to 2x the limit can pass across a window boundary.
 * Memory: expired windows are evicted by evictExpired(); a hard cap on the number
 * of tracked keys makes the limiter fail CLOSED rather than grow without bound.
 */
public final class InMemoryRateLimiter implements RateLimiter {

    private record Window(long endMs, int count) {}

    private final Map<String, Window> windows = new ConcurrentHashMap<>();
    private final Clock clock;
    private final int maxKeys;

    public InMemoryRateLimiter(Clock clock, int maxKeys) {
        this.clock = clock;
        this.maxKeys = maxKeys;
    }

    public InMemoryRateLimiter(Clock clock) {
        this(clock, 100_000);
    }

    @Override
    public RateDecision tryAcquire(String key, RateRule rule) {
        final long now = clock.millis();
        final String k = rule.name() + "|" + key;
        final long windowMs = rule.window().toMillis();

        if (windows.size() >= maxKeys && !windows.containsKey(k)) {
            evictExpired();
            if (windows.size() >= maxKeys) {
                return new RateDecision(false, 0, 1); // fail closed
            }
        }

        AtomicReference<RateDecision> out = new AtomicReference<>();
        windows.compute(k, (kk, w) -> {
            if (w == null || now >= w.endMs()) {
                out.set(new RateDecision(true, rule.maxRequests() - 1, 0));
                return new Window(now + windowMs, 1);
            }
            if (w.count() < rule.maxRequests()) {
                out.set(new RateDecision(true, rule.maxRequests() - w.count() - 1, 0));
                return new Window(w.endMs(), w.count() + 1);
            }
            long retry = Math.max(1, (w.endMs() - now + 999) / 1000);
            out.set(new RateDecision(false, 0, retry));
            return w;
        });
        return out.get();
    }

    @Override
    public void housekeeping() {
        evictExpired();
    }

    public void evictExpired() {
        long now = clock.millis();
        windows.values().removeIf(w -> now >= w.endMs());
    }

    public int trackedKeys() {
        return windows.size();
    }
}
