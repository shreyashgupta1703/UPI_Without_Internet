package com.demo.upimesh.ratelimit;

import com.demo.upimesh.support.RedisTestSupport;
import com.demo.upimesh.support.RespRedisScriptExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The REAL RedisRateLimiter / RedisFailureTracker classes and Lua scripts against a REAL Redis server.
 * Each test uses a unique key prefix, so tests never see each other's state. Skipped without Redis.
 * Time-based behaviour uses short windows and polling (never a fixed sleep) to stay deterministic.
 */
@EnabledIf("com.demo.upimesh.support.RedisTestSupport#isAvailable")
class RedisLimitersContractTest {

    private final List<RespRedisScriptExecutor> opened = new ArrayList<>();
    private String prefix;

    private RespRedisScriptExecutor connect() throws Exception {
        RedisTestSupport.Target t = RedisTestSupport.target();
        RespRedisScriptExecutor c = new RespRedisScriptExecutor(t.host(), t.port(), t.password());
        opened.add(c);
        return c;
    }

    @BeforeEach void newPrefix() { prefix = "test-" + UUID.randomUUID(); }
    @AfterEach void closeAll() throws Exception { for (RespRedisScriptExecutor c : opened) c.close(); }

    private static void eventually(Duration max, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + max.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(50);
        }
        fail("condition not met within " + max);
    }

    // ------------------------------------------------------------------ rate limiter

    @Test
    void limit_is_enforced_and_denial_carries_a_retry_after() throws Exception {
        RedisRateLimiter limiter = new RedisRateLimiter(connect(), prefix);
        RateRule rule = new RateRule("ingest", 3, Duration.ofSeconds(60));
        for (int i = 0; i < 3; i++) assertTrue(limiter.tryAcquire("1.2.3.4", rule).allowed(), "request " + i);
        RateDecision d = limiter.tryAcquire("1.2.3.4", rule);
        assertFalse(d.allowed());
        assertTrue(d.retryAfterSeconds() >= 1 && d.retryAfterSeconds() <= 60, "retryAfter=" + d.retryAfterSeconds());
        assertTrue(limiter.tryAcquire("5.6.7.8", rule).allowed(), "other client unaffected");
    }

    @Test
    void two_application_instances_share_ONE_limit() throws Exception {
        RateRule rule = new RateRule("ingest", 4, Duration.ofSeconds(60));
        RedisRateLimiter instanceA = new RedisRateLimiter(connect(), prefix);
        RedisRateLimiter instanceB = new RedisRateLimiter(connect(), prefix); // separate connection = separate JVM
        int allowed = 0;
        for (int i = 0; i < 4; i++) {
            if (instanceA.tryAcquire("client", rule).allowed()) allowed++;
            if (instanceB.tryAcquire("client", rule).allowed()) allowed++;
        }
        assertEquals(4, allowed, "8 requests over 2 instances, limit 4 => exactly 4 pass (in-memory limiters would allow 8)");
    }

    @Test
    void sixteen_concurrent_clients_can_never_exceed_the_limit() throws Exception {
        RateRule rule = new RateRule("burst", 50, Duration.ofSeconds(60));
        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger allowed = new AtomicInteger();
        List<Future<?>> fs = new ArrayList<>();
        for (int t = 0; t < 16; t++) {
            RedisRateLimiter limiter = new RedisRateLimiter(connect(), prefix);
            fs.add(pool.submit(() -> {
                go.await();
                for (int i = 0; i < 25; i++) if (limiter.tryAcquire("shared", rule).allowed()) allowed.incrementAndGet();
                return null;
            }));
        }
        go.countDown();
        for (Future<?> f : fs) f.get(30, TimeUnit.SECONDS);
        pool.shutdownNow();
        assertEquals(50, allowed.get());
    }

    @Test
    void counters_have_a_ttl_and_disappear_so_redis_memory_cannot_grow_without_bound() throws Exception {
        RespRedisScriptExecutor redis = connect();
        RedisRateLimiter limiter = new RedisRateLimiter(redis, prefix);
        RateRule rule = new RateRule("short", 2, Duration.ofSeconds(1));
        limiter.tryAcquire("c", rule);
        String key = prefix + ":rl:short:{c}";
        long pttl = (Long) redis.command("PTTL", key);
        assertTrue(pttl > 0 && pttl <= 1000, "every counter must carry an expiry, got " + pttl);

        limiter.tryAcquire("c", rule);
        assertFalse(limiter.tryAcquire("c", rule).allowed());
        eventually(Duration.ofSeconds(4), () -> (Long) redis.command("EXISTS", key) == 0L);
        assertTrue(limiter.tryAcquire("c", rule).allowed(), "a new window starts after expiry");
    }

    @Test
    void a_counter_that_somehow_lost_its_ttl_is_repaired_by_the_script() throws Exception {
        RespRedisScriptExecutor redis = connect();
        RedisRateLimiter limiter = new RedisRateLimiter(redis, prefix);
        RateRule rule = new RateRule("repair", 5, Duration.ofSeconds(30));
        String key = prefix + ":rl:repair:{c}";
        redis.command("SET", key, "2");                       // a key with NO expiry (e.g. a bug or manual edit)
        assertEquals(-1L, redis.command("PTTL", key));
        assertTrue(limiter.tryAcquire("c", rule).allowed());
        assertTrue((Long) redis.command("PTTL", key) > 0, "the script must never leave a counter immortal");
    }

    // ------------------------------------------------------------------ failure tracker

    private RedisFailureTracker tracker(RespRedisScriptExecutor redis) {
        return new RedisFailureTracker(redis, prefix, "admin", 3, Duration.ofSeconds(30),
                Duration.ofSeconds(1), Duration.ofSeconds(4));
    }

    @Test
    void lockout_after_threshold_expires_and_backs_off_exponentially() throws Exception {
        RespRedisScriptExecutor redis = connect();
        RedisFailureTracker t = tracker(redis);
        t.recordFailure("ip"); t.recordFailure("ip");
        assertEquals(0, t.retryAfterSeconds("ip"), "below the threshold");
        t.recordFailure("ip");
        assertEquals(1, t.retryAfterSeconds("ip"), "first lockout = base (1s)");
        for (int i = 0; i < 5; i++) t.recordFailure("ip"); // while locked: ignored, must not extend
        assertEquals(1, t.retryAfterSeconds("ip"));

        eventually(Duration.ofSeconds(4), () -> t.retryAfterSeconds("ip") == 0);
        for (int i = 0; i < 3; i++) t.recordFailure("ip");
        assertEquals(2, t.retryAfterSeconds("ip"), "second lockout doubles");
        eventually(Duration.ofSeconds(5), () -> t.retryAfterSeconds("ip") == 0);
        for (int i = 0; i < 3; i++) t.recordFailure("ip");
        eventually(Duration.ofSeconds(1), () -> t.retryAfterSeconds("ip") > 0);
        assertEquals(4, t.retryAfterSeconds("ip"), "third lockout = 4s");
        eventually(Duration.ofSeconds(6), () -> t.retryAfterSeconds("ip") == 0);
        for (int i = 0; i < 3; i++) t.recordFailure("ip");
        assertEquals(4, t.retryAfterSeconds("ip"), "capped at the maximum (4s)");
    }

    @Test
    void lockout_is_shared_between_instances_and_cleared_by_success() throws Exception {
        RedisFailureTracker instanceA = tracker(connect());
        RedisFailureTracker instanceB = tracker(connect());
        instanceA.recordFailure("ip"); instanceB.recordFailure("ip"); instanceA.recordFailure("ip");
        assertTrue(instanceB.retryAfterSeconds("ip") > 0, "3 failures spread over 2 instances lock both");
        instanceB.recordSuccess("ip");
        assertEquals(0, instanceA.retryAfterSeconds("ip"));
    }

    @Test
    void every_lockout_key_has_a_ttl() throws Exception {
        RespRedisScriptExecutor redis = connect();
        RedisFailureTracker t = tracker(redis);
        for (int i = 0; i < 3; i++) t.recordFailure("ip");
        String base = prefix + ":lo:admin:{ip}";
        for (String suffix : new String[]{":lock", ":level"}) {
            assertTrue((Long) redis.command("PTTL", base + suffix) > 0, suffix + " must expire");
        }
        t.recordFailure("ip2");
        assertTrue((Long) redis.command("PTTL", prefix + ":lo:admin:{ip2}:fails") > 0, "counter must expire");
    }

    @Test
    void resilient_wrapper_survives_a_dead_connection_on_a_real_redis() throws Exception {
        RespRedisScriptExecutor doomed = connect();
        AtomicInteger fallback = new AtomicInteger();
        RateRule rule = new RateRule("x", 1, Duration.ofSeconds(60));
        ResilientRateLimiter r = new ResilientRateLimiter(new RedisRateLimiter(doomed, prefix),
                new InMemoryRateLimiter(java.time.Clock.systemUTC()), java.time.Clock.systemUTC(),
                Duration.ofSeconds(1), fallback::incrementAndGet);
        assertTrue(r.tryAcquire("c", rule).allowed());
        doomed.close();                                   // the network connection to Redis dies
        assertTrue(r.tryAcquire("other", rule).allowed(), "request still served");
        assertFalse(r.tryAcquire("other", rule).allowed(), "and still limited, locally");
        assertTrue(fallback.get() >= 1);
    }
}
