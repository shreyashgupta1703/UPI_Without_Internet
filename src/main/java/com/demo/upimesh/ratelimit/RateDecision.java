package com.demo.upimesh.ratelimit;

public record RateDecision(boolean allowed, int remaining, long retryAfterSeconds) {}
