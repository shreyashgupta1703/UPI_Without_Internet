package com.demo.upimesh.support;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

/** A controllable clock: tests advance time explicitly instead of sleeping. */
public final class TestClock extends Clock {
    private volatile long millis = 1_700_000_000_000L;
    public void advance(Duration d) { millis += d.toMillis(); }
    @Override public ZoneId getZone() { return ZoneOffset.UTC; }
    @Override public Clock withZone(ZoneId z) { return this; }
    @Override public Instant instant() { return Instant.ofEpochMilli(millis); }
    @Override public long millis() { return millis; }
}
