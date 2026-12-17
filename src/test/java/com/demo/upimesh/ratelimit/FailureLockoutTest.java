package com.demo.upimesh.ratelimit;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class FailureLockoutTest {

    private final InMemoryRateLimiterTest.TestClock clock = new InMemoryRateLimiterTest.TestClock();
    private final FailureLockout lockout = new FailureLockout(clock, 3,
            Duration.ofMinutes(5), Duration.ofSeconds(30), Duration.ofMinutes(10));

    private void fail(int n) { for (int i = 0; i < n; i++) lockout.recordFailure("ip1"); }

    @Test void below_threshold_is_not_locked() {
        fail(2);
        assertFalse(lockout.isLocked("ip1"));
    }

    @Test void reaching_threshold_locks_for_the_base_duration() {
        fail(3);
        assertTrue(lockout.isLocked("ip1"));
        assertEquals(30, lockout.retryAfterSeconds("ip1"));
        clock.advance(Duration.ofSeconds(30));
        assertFalse(lockout.isLocked("ip1"), "lock expires");
    }

    @Test void repeated_lockouts_back_off_exponentially_up_to_the_cap() {
        long[] expected = {30, 60, 120, 240, 480, 600, 600};
        for (long exp : expected) {
            fail(3);
            assertEquals(exp, lockout.retryAfterSeconds("ip1"));
            clock.advance(Duration.ofSeconds(exp));
        }
    }

    @Test void failures_while_locked_do_not_extend_the_lock() {
        fail(3);
        clock.advance(Duration.ofSeconds(10));
        fail(5);
        assertEquals(20, lockout.retryAfterSeconds("ip1"));
    }

    @Test void old_failures_outside_the_window_are_forgotten() {
        fail(2);
        clock.advance(Duration.ofMinutes(6));
        fail(2);
        assertFalse(lockout.isLocked("ip1"));
    }

    @Test void success_clears_state_and_keys_are_independent() {
        fail(3);
        assertTrue(lockout.isLocked("ip1"));
        assertFalse(lockout.isLocked("ip2"));
        lockout.recordSuccess("ip1");
        assertFalse(lockout.isLocked("ip1"));
        fail(2);
        assertFalse(lockout.isLocked("ip1"), "counter restarted");
    }
}
