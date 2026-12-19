package com.demo.upimesh.ratelimit;

import java.util.List;

/**
 * Distributed fixed-window rate limiter: the counter lives in Redis, so N application instances share ONE
 * limit. One atomic Lua call per decision (INCR + PEXPIRE + PTTL), no race between "read" and "write".
 *
 * Every key carries a TTL equal to the window, so Redis memory is bounded by (active clients x rules) and
 * old counters disappear on their own. Same boundary caveat as the in-memory version (fixed window).
 *
 * Failure behaviour is NOT decided here: this class throws when Redis is unavailable and
 * ResilientRateLimiter decides what to do about it.
 */
public final class RedisRateLimiter implements RateLimiter {

    private final RedisScriptExecutor redis;
    private final String prefix;

    public RedisRateLimiter(RedisScriptExecutor redis, String keyPrefix) {
        this.redis = redis;
        this.prefix = keyPrefix;
    }

    @Override
    public RateDecision tryAcquire(String key, RateRule rule) {
        String redisKey = prefix + ":rl:" + rule.name() + ":{" + key + "}";
        List<Long> r = redis.eval(RedisScripts.RATE_LIMIT, List.of(redisKey),
                List.of(String.valueOf(rule.window().toMillis())));
        long count = r.get(0);
        long ttlMs = r.get(1);
        if (count <= rule.maxRequests()) {
            return new RateDecision(true, (int) (rule.maxRequests() - count), 0);
        }
        return new RateDecision(false, 0, Math.max(1, (ttlMs + 999) / 1000));
    }
}
