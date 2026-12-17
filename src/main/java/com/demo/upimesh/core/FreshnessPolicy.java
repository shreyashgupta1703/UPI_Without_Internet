package com.demo.upimesh.core;

/**
 * Timestamp freshness check (one of the replay-protection layers).
 *
 * The window is long by default (24h) because the whole point of the mesh is
 * that packets can sit on offline phones for hours. The nonce/idempotency
 * records in the database must therefore be retained for at least
 * maxAge + clockSkew, which they are (they are never deleted).
 */
public final class FreshnessPolicy {

    public enum Result { FRESH, STALE, FUTURE_DATED }

    private final long maxAgeMillis;
    private final long clockSkewMillis;

    public FreshnessPolicy(long maxAgeSeconds, long clockSkewSeconds) {
        if (maxAgeSeconds <= 0 || clockSkewSeconds < 0) {
            throw new IllegalArgumentException("maxAgeSeconds must be > 0 and clockSkewSeconds >= 0");
        }
        this.maxAgeMillis = maxAgeSeconds * 1000L;
        this.clockSkewMillis = clockSkewSeconds * 1000L;
    }

    public Result check(long signedAtMillis, long nowMillis) {
        long age = nowMillis - signedAtMillis;
        if (age > maxAgeMillis) return Result.STALE;
        if (age < -clockSkewMillis) return Result.FUTURE_DATED;
        return Result.FRESH;
    }
}
