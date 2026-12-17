package com.demo.upimesh.ratelimit;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** Deterministic: a controllable clock replaces sleeps. */
class InMemoryRateLimiterTest {

    static final class TestClock extends Clock {
        private volatile long millis = 1_700_000_000_000L;
        void advance(Duration d) { millis += d.toMillis(); }
        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId z) { return this; }
        @Override public Instant instant() { return Instant.ofEpochMilli(millis); }
        @Override public long millis() { return millis; }
    }

    private final TestClock clock = new TestClock();
    private final InMemoryRateLimiter limiter = new InMemoryRateLimiter(clock);
    private final RateRule rule = new RateRule("ingest", 3, Duration.ofMinutes(1));

    @Test
    void allows_up_to_the_limit_then_denies_with_retry_after() {
        for (int i = 0; i < 3; i++) assertTrue(limiter.tryAcquire("ip1", rule).allowed(), "request " + i);
        RateDecision d = limiter.tryAcquire("ip1", rule);
        assertFalse(d.allowed());
        assertEquals(60, d.retryAfterSeconds());
        assertEquals(0, d.remaining());
    }

    @Test
    void remaining_counts_down() {
        assertEquals(2, limiter.tryAcquire("ip1", rule).remaining());
        assertEquals(1, limiter.tryAcquire("ip1", rule).remaining());
        assertEquals(0, limiter.tryAcquire("ip1", rule).remaining());
    }

    @Test
    void window_expiry_resets_the_counter() {
        for (int i = 0; i < 3; i++) limiter.tryAcquire("ip1", rule);
        assertFalse(limiter.tryAcquire("ip1", rule).allowed());
        clock.advance(Duration.ofSeconds(59));
        RateDecision still = limiter.tryAcquire("ip1", rule);
        assertFalse(still.allowed());
        assertEquals(1, still.retryAfterSeconds());
        clock.advance(Duration.ofSeconds(1));
        assertTrue(limiter.tryAcquire("ip1", rule).allowed(), "new window");
    }

    @Test
    void keys_and_rules_are_isolated() {
        for (int i = 0; i < 3; i++) limiter.tryAcquire("ip1", rule);
        assertFalse(limiter.tryAcquire("ip1", rule).allowed());
        assertTrue(limiter.tryAcquire("ip2", rule).allowed(), "other client unaffected");
        assertTrue(limiter.tryAcquire("ip1", new RateRule("other", 3, Duration.ofMinutes(1))).allowed(), "other rule unaffected");
    }

    @Test
    void concurrent_callers_can_never_exceed_the_limit() throws Exception {
        RateRule big = new RateRule("burst", 50, Duration.ofMinutes(1));
        int threads = 16, perThread = 25;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger allowed = new AtomicInteger();
        java.util.List<Future<?>> fs = new java.util.ArrayList<>();
        for (int t = 0; t < threads; t++) {
            fs.add(pool.submit(() -> {
                go.await();
                for (int i = 0; i < perThread; i++) if (limiter.tryAcquire("shared", big).allowed()) allowed.incrementAndGet();
                return null;
            }));
        }
        go.countDown();
        for (Future<?> f : fs) f.get(30, TimeUnit.SECONDS);
        pool.shutdownNow();
        assertEquals(50, allowed.get(), "exactly the limit, no more, no less");
    }

    @Test
    void eviction_removes_expired_windows_and_cap_fails_closed() {
        InMemoryRateLimiter small = new InMemoryRateLimiter(clock, 2);
        assertTrue(small.tryAcquire("a", rule).allowed());
        assertTrue(small.tryAcquire("b", rule).allowed());
        assertFalse(small.tryAcquire("c", rule).allowed(), "table full => fail closed");
        clock.advance(Duration.ofMinutes(2));
        assertTrue(small.tryAcquire("c", rule).allowed(), "expired entries evicted to make room");
        assertEquals(1, small.trackedKeys());
    }

    @Test
    void invalid_rules_are_rejected() {
        assertThrows(IllegalArgumentException.class, () -> new RateRule("x", 0, Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> new RateRule("x", 1, Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> new RateRule("", 1, Duration.ofSeconds(1)));
    }
}
