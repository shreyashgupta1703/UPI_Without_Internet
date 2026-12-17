package com.demo.upimesh.ratelimit;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class AbuseProtectionTest {

    private final InMemoryRateLimiterTest.TestClock clock = new InMemoryRateLimiterTest.TestClock();

    private AbuseProtection protection() {
        return new AbuseProtection(new InMemoryRateLimiter(clock),
                new FailureLockout(clock, 3, Duration.ofMinutes(5), Duration.ofSeconds(30), Duration.ofMinutes(15)),
                new FailureLockout(clock, 2, Duration.ofMinutes(5), Duration.ofSeconds(60), Duration.ofMinutes(15)),
                5, 3, 4, 2);
    }

    @Test void ingest_per_ip_limit_returns_retry_after_then_resets() {
        AbuseProtection p = protection();
        for (int i = 0; i < 5; i++) assertEquals(0, p.admitIngest("1.1.1.1"));
        assertEquals(60, p.admitIngest("1.1.1.1"));
        assertEquals(0, p.admitIngest("2.2.2.2"), "other IP unaffected");
        clock.advance(Duration.ofMinutes(1));
        assertEquals(0, p.admitIngest("1.1.1.1"));
    }

    @Test void repeated_invalid_packets_lock_the_ip_with_backoff() {
        AbuseProtection p = protection();
        for (int i = 0; i < 3; i++) p.recordIngestFailure("9.9.9.9");
        assertEquals(30, p.admitIngest("9.9.9.9"), "locked even though the rate limit has plenty of room");
        clock.advance(Duration.ofSeconds(30));
        assertEquals(0, p.admitIngest("9.9.9.9"));
        for (int i = 0; i < 3; i++) p.recordIngestFailure("9.9.9.9");
        assertEquals(60, p.admitIngest("9.9.9.9"), "second lockout is longer");
    }

    @Test void admin_failures_lock_and_success_clears() {
        AbuseProtection p = protection();
        p.recordAdminFailure("3.3.3.3");
        p.recordAdminSuccess("3.3.3.3");
        p.recordAdminFailure("3.3.3.3");
        assertEquals(0, p.admitAdmin("3.3.3.3"), "success reset the counter");
        p.recordAdminFailure("3.3.3.3");
        assertEquals(60, p.admitAdmin("3.3.3.3"));
    }

    @Test void admin_and_public_have_independent_limits() {
        AbuseProtection p = protection();
        for (int i = 0; i < 3; i++) assertEquals(0, p.admitAdmin("4.4.4.4"));
        assertTrue(p.admitAdmin("4.4.4.4") > 0);
        assertEquals(0, p.admitPublic("4.4.4.4"));
    }

    @Test void per_sender_limit_is_isolated_per_account() {
        AbuseProtection p = protection();
        assertTrue(p.admitSender("alice@demo").allowed());
        assertTrue(p.admitSender("alice@demo").allowed());
        RateDecision denied = p.admitSender("alice@demo");
        assertFalse(denied.allowed());
        assertTrue(denied.retryAfterSeconds() > 0);
        assertTrue(p.admitSender("bob@demo").allowed());
    }

    @Test void null_ip_is_ignored_for_failure_recording() {
        assertDoesNotThrow(() -> protection().recordIngestFailure(null));
    }

    @Test void housekeeping_does_not_break_state() {
        AbuseProtection p = protection();
        p.admitIngest("1.1.1.1");
        p.recordIngestFailure("1.1.1.1");
        assertDoesNotThrow(p::housekeeping);
    }
}
