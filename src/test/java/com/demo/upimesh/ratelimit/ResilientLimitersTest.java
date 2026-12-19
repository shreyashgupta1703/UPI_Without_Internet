package com.demo.upimesh.ratelimit;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** Redis-outage behaviour: fall back to local limits, behind a circuit breaker. Deterministic (fake clock). */
class ResilientLimitersTest {

    private final InMemoryRateLimiterTest.TestClock clock = new InMemoryRateLimiterTest.TestClock();
    private final RateRule rule = new RateRule("ingest", 2, Duration.ofMinutes(1));
    private final AtomicInteger fallbackUsed = new AtomicInteger();

    /** A "Redis" limiter that can be switched off. */
    static final class FlakyLimiter implements RateLimiter {
        volatile boolean down = false;
        final AtomicInteger calls = new AtomicInteger();
        final RateLimiter real;
        FlakyLimiter(RateLimiter real) { this.real = real; }
        @Override public RateDecision tryAcquire(String key, RateRule rule) {
            calls.incrementAndGet();
            if (down) throw new IllegalStateException("redis: connection refused");
            return real.tryAcquire(key, rule);
        }
    }

    @Test
    void while_redis_is_up_the_shared_limiter_decides_and_the_fallback_is_not_used() {
        FlakyLimiter redis = new FlakyLimiter(new InMemoryRateLimiter(clock));
        ResilientRateLimiter r = new ResilientRateLimiter(redis, new InMemoryRateLimiter(clock), clock,
                Duration.ofSeconds(5), fallbackUsed::incrementAndGet);
        assertTrue(r.tryAcquire("ip", rule).allowed());
        assertTrue(r.tryAcquire("ip", rule).allowed());
        assertFalse(r.tryAcquire("ip", rule).allowed());
        assertEquals(0, fallbackUsed.get());
    }

    @Test
    void redis_failure_does_not_fail_the_request_and_local_limits_still_apply() {
        FlakyLimiter redis = new FlakyLimiter(new InMemoryRateLimiter(clock));
        redis.down = true;
        ResilientRateLimiter r = new ResilientRateLimiter(redis, new InMemoryRateLimiter(clock), clock,
                Duration.ofSeconds(5), fallbackUsed::incrementAndGet);
        assertTrue(r.tryAcquire("ip", rule).allowed(), "no exception reaches the caller");
        assertTrue(r.tryAcquire("ip", rule).allowed());
        assertFalse(r.tryAcquire("ip", rule).allowed(), "still protected: the local limiter enforces the limit");
        assertEquals(3, fallbackUsed.get());
    }

    @Test
    void circuit_breaker_stops_hammering_a_dead_redis_then_probes_again_and_recovers() {
        FlakyLimiter redis = new FlakyLimiter(new InMemoryRateLimiter(clock));
        redis.down = true;
        ResilientRateLimiter r = new ResilientRateLimiter(redis, new InMemoryRateLimiter(clock), clock,
                Duration.ofSeconds(5), fallbackUsed::incrementAndGet);

        r.tryAcquire("a", rule);
        r.tryAcquire("b", rule);
        r.tryAcquire("c", rule);
        assertEquals(1, redis.calls.get(), "breaker open: Redis is not called again during the cooldown");

        clock.advance(Duration.ofSeconds(5));
        r.tryAcquire("d", rule);
        assertEquals(2, redis.calls.get(), "after the cooldown exactly one probe goes to Redis");

        redis.down = false;
        clock.advance(Duration.ofSeconds(5));
        int before = fallbackUsed.get();
        assertTrue(r.tryAcquire("e", rule).allowed());
        assertEquals(before, fallbackUsed.get(), "recovered: Redis answers again, no fallback");
    }

    // ---------------------------------------------------------------- lockout state

    static final class FlakyTracker implements FailureTracker {
        volatile boolean down = false;
        final FailureLockout real;
        FlakyTracker(FailureLockout real) { this.real = real; }
        private void check() { if (down) throw new IllegalStateException("redis: timeout"); }
        @Override public long retryAfterSeconds(String key) { check(); return real.retryAfterSeconds(key); }
        @Override public void recordFailure(String key) { check(); real.recordFailure(key); }
        @Override public void recordSuccess(String key) { check(); real.recordSuccess(key); }
    }

    private FailureLockout lockout() {
        return new FailureLockout(clock, 3, Duration.ofMinutes(5), Duration.ofSeconds(30), Duration.ofMinutes(10));
    }

    @Test
    void lockout_keeps_working_locally_when_redis_is_down() {
        FlakyTracker redis = new FlakyTracker(lockout());
        redis.down = true;
        ResilientFailureTracker t = new ResilientFailureTracker(redis, lockout(), clock,
                Duration.ofSeconds(5), fallbackUsed::incrementAndGet);
        for (int i = 0; i < 3; i++) t.recordFailure("ip");
        assertEquals(30, t.retryAfterSeconds("ip"), "attacker is still locked out during a Redis outage");
        t.recordSuccess("ip");
        assertEquals(0, t.retryAfterSeconds("ip"));
        assertTrue(fallbackUsed.get() > 0);
    }

    @Test
    void lockout_uses_the_shared_state_when_redis_is_up() {
        FlakyTracker redis = new FlakyTracker(lockout());
        FailureLockout local = lockout();
        ResilientFailureTracker t = new ResilientFailureTracker(redis, local, clock,
                Duration.ofSeconds(5), fallbackUsed::incrementAndGet);
        for (int i = 0; i < 3; i++) t.recordFailure("ip");
        assertEquals(30, t.retryAfterSeconds("ip"));
        assertEquals(0, local.retryAfterSeconds("ip"), "local state untouched while Redis is healthy");
        assertEquals(0, fallbackUsed.get());
    }
}
