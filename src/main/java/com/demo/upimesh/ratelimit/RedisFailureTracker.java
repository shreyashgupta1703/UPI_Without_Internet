package com.demo.upimesh.ratelimit;

import java.time.Duration;
import java.util.List;

/**
 * Failed-attempt lockout shared by all instances, same semantics as the in-memory FailureLockout:
 * after maxFailures inside failureWindow the key is locked for baseLock, then 2x, 4x ... up to maxLock.
 * A success clears the key. All three Redis keys per client have a TTL, so nothing lives forever.
 */
public final class RedisFailureTracker implements FailureTracker {

    private final RedisScriptExecutor redis;
    private final String prefix;
    private final int maxFailures;
    private final long failureWindowMs;
    private final long baseLockMs;
    private final long maxLockMs;

    public RedisFailureTracker(RedisScriptExecutor redis, String keyPrefix, String name, int maxFailures,
                               Duration failureWindow, Duration baseLock, Duration maxLock) {
        if (maxFailures <= 0) throw new IllegalArgumentException("maxFailures must be > 0");
        this.redis = redis;
        this.prefix = keyPrefix + ":lo:" + name;
        this.maxFailures = maxFailures;
        this.failureWindowMs = failureWindow.toMillis();
        this.baseLockMs = baseLock.toMillis();
        this.maxLockMs = maxLock.toMillis();
    }

    private List<String> keys(String key) {
        String tag = "{" + key + "}"; // hash tag: all three keys land on the same Redis Cluster slot
        return List.of(prefix + ":" + tag + ":fails", prefix + ":" + tag + ":lock", prefix + ":" + tag + ":level");
    }

    @Override
    public long retryAfterSeconds(String key) {
        long ms = redis.eval(RedisScripts.FAILURE_RETRY_AFTER, List.of(keys(key).get(1)), List.of()).get(0);
        return ms <= 0 ? 0 : Math.max(1, (ms + 999) / 1000);
    }

    @Override
    public void recordFailure(String key) {
        redis.eval(RedisScripts.FAILURE_RECORD, keys(key), List.of(
                String.valueOf(maxFailures), String.valueOf(failureWindowMs), String.valueOf(baseLockMs),
                String.valueOf(maxLockMs), String.valueOf(failureWindowMs + maxLockMs)));
    }

    @Override
    public void recordSuccess(String key) {
        redis.eval(RedisScripts.FAILURE_CLEAR, keys(key), List.of());
    }
}
