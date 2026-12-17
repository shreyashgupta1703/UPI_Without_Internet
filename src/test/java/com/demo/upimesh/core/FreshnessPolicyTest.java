package com.demo.upimesh.core;

import org.junit.jupiter.api.Test;

import static com.demo.upimesh.core.FreshnessPolicy.Result.*;
import static org.junit.jupiter.api.Assertions.*;

/** REPLAY PROTECTION (layer 1): timestamp freshness. Deterministic: time is a parameter. */
class FreshnessPolicyTest {

    private final FreshnessPolicy policy = new FreshnessPolicy(3600, 300); // 1h max age, 5min skew
    private static final long NOW = 1_700_000_000_000L;

    @Test void recent_is_fresh() { assertEquals(FRESH, policy.check(NOW - 1000, NOW)); }
    @Test void exactly_at_max_age_is_still_fresh() { assertEquals(FRESH, policy.check(NOW - 3_600_000, NOW)); }
    @Test void older_than_max_age_is_stale() { assertEquals(STALE, policy.check(NOW - 3_600_001, NOW)); }
    @Test void slightly_in_the_future_is_tolerated_as_clock_skew() { assertEquals(FRESH, policy.check(NOW + 299_000, NOW)); }
    @Test void exactly_at_skew_limit_is_tolerated() { assertEquals(FRESH, policy.check(NOW + 300_000, NOW)); }
    @Test void beyond_skew_is_future_dated() { assertEquals(FUTURE_DATED, policy.check(NOW + 300_001, NOW)); }
    @Test void invalid_configuration_is_rejected() {
        assertThrows(IllegalArgumentException.class, () -> new FreshnessPolicy(0, 1));
        assertThrows(IllegalArgumentException.class, () -> new FreshnessPolicy(1, -1));
    }
}
