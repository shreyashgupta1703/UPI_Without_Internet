package com.demo.upimesh.config;

import com.demo.upimesh.core.FreshnessPolicy;
import com.demo.upimesh.core.OpsMetrics;
import com.demo.upimesh.crypto.HybridCryptoService;
import com.demo.upimesh.crypto.ServerKeyHolder;
import com.demo.upimesh.ratelimit.AbuseProtection;
import com.demo.upimesh.ratelimit.FailureLockout;
import com.demo.upimesh.ratelimit.InMemoryRateLimiter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.time.Clock;
import java.time.Duration;

@Configuration
@EnableScheduling
public class AppConfig {

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }

    /** Validates security configuration at startup; the application refuses to start if it is unsafe. */
    @Bean
    public SecuritySettings securitySettings(
            @Value("${upi.security.environment:dev}") String environment,
            @Value("${upi.security.admin-token:}") String adminToken,
            @Value("${upi.crypto.private-key:}") String serverPrivateKey,
            @Value("${upi.demo.enabled:true}") boolean demoEnabled,
            @Value("${spring.datasource.url:}") String databaseUrl) {
        SecuritySettings s = new SecuritySettings(environment, adminToken, serverPrivateKey, demoEnabled, databaseUrl);
        s.validate();
        return s;
    }

    @Bean
    public HybridCryptoService hybridCryptoService(ServerKeyHolder keys) {
        return new HybridCryptoService(keys);
    }

    @Bean
    public FreshnessPolicy freshnessPolicy(
            @Value("${upi.mesh.packet-max-age-seconds:86400}") long maxAgeSeconds,
            @Value("${upi.mesh.clock-skew-seconds:300}") long clockSkewSeconds) {
        return new FreshnessPolicy(maxAgeSeconds, clockSkewSeconds);
    }

    @Bean
    public OpsMetrics opsMetrics() {
        return new OpsMetrics();
    }

    /**
     * Single-JVM, in-memory rate limiting. For several instances replace the RateLimiter with a
     * Redis-backed implementation (see README, "Production scaling").
     */
    @Bean
    public AbuseProtection abuseProtection(
            Clock clock,
            @Value("${upi.ratelimit.ingest-per-ip-per-minute:600}") int ingestPerIp,
            @Value("${upi.ratelimit.admin-per-ip-per-minute:120}") int adminPerIp,
            @Value("${upi.ratelimit.public-per-ip-per-minute:300}") int publicPerIp,
            @Value("${upi.ratelimit.per-sender-per-minute:30}") int perSender,
            @Value("${upi.ratelimit.ingest-failures-before-lockout:20}") int ingestFailures,
            @Value("${upi.ratelimit.admin-failures-before-lockout:5}") int adminFailures,
            @Value("${upi.ratelimit.lockout-base-seconds:30}") long lockBaseSeconds,
            @Value("${upi.ratelimit.lockout-max-seconds:900}") long lockMaxSeconds) {
        Duration window = Duration.ofMinutes(5);
        Duration base = Duration.ofSeconds(lockBaseSeconds);
        Duration max = Duration.ofSeconds(lockMaxSeconds);
        return new AbuseProtection(
                new InMemoryRateLimiter(clock),
                new FailureLockout(clock, ingestFailures, window, base, max),
                new FailureLockout(clock, adminFailures, window, base, max),
                ingestPerIp, adminPerIp, publicPerIp, perSender);
    }
}
