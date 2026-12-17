package com.demo.upimesh.ratelimit;

import java.time.Duration;

/**
 * One place that knows every abuse-protection rule of the API. Pure Java (no Spring),
 * built on the RateLimiter abstraction so the backing store can later be Redis.
 *
 * All admit* methods return 0 when the request may proceed, otherwise the number of
 * seconds the caller should wait (used for the HTTP 429 Retry-After header).
 *
 *  - per-IP request limits, separately for ingest / admin / public endpoints
 *  - failed-attempt lockout with exponential backoff: invalid packets (bad ciphertext,
 *    bad signature) per IP on ingest, bad admin tokens per IP on admin endpoints
 *  - per-sender payment limit, applied only AFTER the signature is verified, so an
 *    attacker cannot burn a victim's quota with forged packets
 *
 * The project has no OTP / login endpoints, so there is nothing to limit there; the
 * admin-token check is the only credential check and is covered by the admin lockout.
 */
public final class AbuseProtection {

    private final RateLimiter limiter;
    private final FailureLockout ingestFailures;
    private final FailureLockout adminFailures;
    private final RateRule ingestRule;
    private final RateRule adminRule;
    private final RateRule publicRule;
    private final RateRule senderRule;

    public AbuseProtection(RateLimiter limiter, FailureLockout ingestFailures, FailureLockout adminFailures,
                           int ingestPerIpPerMinute, int adminPerIpPerMinute,
                           int publicPerIpPerMinute, int perSenderPerMinute) {
        this.limiter = limiter;
        this.ingestFailures = ingestFailures;
        this.adminFailures = adminFailures;
        Duration minute = Duration.ofMinutes(1);
        this.ingestRule = new RateRule("ip-ingest", ingestPerIpPerMinute, minute);
        this.adminRule = new RateRule("ip-admin", adminPerIpPerMinute, minute);
        this.publicRule = new RateRule("ip-public", publicPerIpPerMinute, minute);
        this.senderRule = new RateRule("sender-payments", perSenderPerMinute, minute);
    }

    public long admitIngest(String ip) {
        long lock = ingestFailures.retryAfterSeconds(ip);
        if (lock > 0) return lock;
        return retryAfter(limiter.tryAcquire(ip, ingestRule));
    }

    public long admitAdmin(String ip) {
        long lock = adminFailures.retryAfterSeconds(ip);
        if (lock > 0) return lock;
        return retryAfter(limiter.tryAcquire(ip, adminRule));
    }

    public long admitPublic(String ip) {
        return retryAfter(limiter.tryAcquire(ip, publicRule));
    }

    public RateDecision admitSender(String senderVpa) {
        return limiter.tryAcquire(senderVpa, senderRule);
    }

    public void recordIngestFailure(String ip) { if (ip != null) ingestFailures.recordFailure(ip); }
    public void recordAdminFailure(String ip) { if (ip != null) adminFailures.recordFailure(ip); }
    public void recordAdminSuccess(String ip) { if (ip != null) adminFailures.recordSuccess(ip); }

    /** Periodic cleanup so tracking tables cannot grow without bound. */
    public void housekeeping() {
        if (limiter instanceof InMemoryRateLimiter mem) mem.evictExpired();
        ingestFailures.evictIdle();
        adminFailures.evictIdle();
    }

    private static long retryAfter(RateDecision d) {
        return d.allowed() ? 0 : Math.max(1, d.retryAfterSeconds());
    }
}
