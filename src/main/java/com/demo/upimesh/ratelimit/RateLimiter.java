package com.demo.upimesh.ratelimit;

/**
 * Rate-limiter abstraction.
 *
 * InMemoryRateLimiter - correct for a SINGLE JVM only (dev, tests, and the fallback when Redis is down).
 * RedisRateLimiter     - one shared limit across all instances (production, upi.redis.enabled=true).
 * Running N instances with only the in-memory limiter gives an effective limit of N x the configured value.
 */
public interface RateLimiter {
    RateDecision tryAcquire(String key, RateRule rule);

    /** Periodic cleanup of local state. Redis-backed limiters need none (their keys expire on their own). */
    default void housekeeping() {}
}
