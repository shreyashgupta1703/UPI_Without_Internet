package com.demo.upimesh.ratelimit;

/** Failed-attempt tracking with lockout. In-memory (FailureLockout) or Redis (RedisFailureTracker). */
public interface FailureTracker {
    /** Seconds until the key may try again; 0 if it is not locked. */
    long retryAfterSeconds(String key);
    void recordFailure(String key);
    void recordSuccess(String key);
    /** Drop idle local state. Redis state expires by itself, so this is a no-op there. */
    default void evictIdle() {}
}
