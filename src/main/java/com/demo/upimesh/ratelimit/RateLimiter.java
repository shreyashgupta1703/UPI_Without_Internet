package com.demo.upimesh.ratelimit;

/**
 * Rate-limiter abstraction.
 *
 * IMPLEMENTED NOW: InMemoryRateLimiter - correct for a SINGLE JVM only.
 * FUTURE PRODUCTION: a Redis-backed implementation of this interface (atomic
 * INCR + EXPIRE, or a Lua script) so that limits are shared across instances.
 * Running N instances behind a load balancer with the in-memory limiter gives
 * an effective limit of N x the configured value.
 */
public interface RateLimiter {
    RateDecision tryAcquire(String key, RateRule rule);
}
