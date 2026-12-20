package com.demo.upimesh.ratelimit;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Failed-attempt limiter with exponential backoff (temporary lockout).
 *
 * After maxFailures failures inside failureWindow the key is locked for
 * baseLock, then 2x, 4x ... up to maxLock on each further lockout. A success
 * clears the key. Same single-JVM caveat as InMemoryRateLimiter.
 */
public final class FailureLockout implements FailureTracker {

    private record State(int failures, long windowStartMs, long lockedUntilMs, int level, long lastActivityMs) {}

    private final Map<String, State> states = new ConcurrentHashMap<>();
    private final Clock clock;
    private final int maxFailures;
    private final long failureWindowMs;
    private final long baseLockMs;
    private final long maxLockMs;

    public FailureLockout(Clock clock, int maxFailures, Duration failureWindow, Duration baseLock, Duration maxLock) {
        if (maxFailures <= 0) throw new IllegalArgumentException("maxFailures must be > 0");
        this.clock = clock;
        this.maxFailures = maxFailures;
        this.failureWindowMs = failureWindow.toMillis();
        this.baseLockMs = baseLock.toMillis();
        this.maxLockMs = maxLock.toMillis();
    }

    /** Seconds until the key may try again; 0 if it is not locked. */
    @Override
    public long retryAfterSeconds(String key) {
        State s = states.get(key);
        long now = clock.millis();
        if (s == null || s.lockedUntilMs() <= now) return 0;
        return Math.max(1, (s.lockedUntilMs() - now + 999) / 1000);
    }

    public boolean isLocked(String key) {
        return retryAfterSeconds(key) > 0;
    }

    @Override
    public void recordFailure(String key) {
        final long now = clock.millis();
        states.compute(key, (k, s) -> {
            if (s == null) s = new State(0, now, 0, 0, now);
            if (s.lockedUntilMs() > now) return s; // already locked: do not extend
            boolean newWindow = s.failures() == 0 || now - s.windowStartMs() >= failureWindowMs;
            int failures = newWindow ? 1 : s.failures() + 1;
            long windowStart = newWindow ? now : s.windowStartMs();
            if (failures >= maxFailures) {
                int level = s.level() + 1;
                long lock = Math.min(maxLockMs, baseLockMs << Math.min(level - 1, 20));
                return new State(0, now, now + lock, level, now);
            }
            return new State(failures, windowStart, s.lockedUntilMs(), s.level(), now);
        });
    }

    @Override
    public void recordSuccess(String key) {
        states.remove(key);
    }

    /** Drop entries idle for longer than the failure window plus the max lock duration. */
    @Override
    public void evictIdle() {
        long cutoff = clock.millis() - failureWindowMs - maxLockMs;
        states.values().removeIf(s -> s.lastActivityMs() < cutoff && s.lockedUntilMs() < clock.millis());
    }
}
