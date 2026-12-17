package com.demo.upimesh.config;

import com.demo.upimesh.ratelimit.AbuseProtection;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Periodically evicts expired rate-limit windows so the in-memory tables stay bounded. */
@Component
public class AbuseProtectionJanitor {

    private final AbuseProtection protection;

    public AbuseProtectionJanitor(AbuseProtection protection) {
        this.protection = protection;
    }

    @Scheduled(fixedDelay = 60_000)
    public void run() {
        protection.housekeeping();
    }
}
