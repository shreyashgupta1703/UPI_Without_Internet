package com.demo.upimesh.config;

import com.demo.upimesh.core.FreshnessPolicy;
import com.demo.upimesh.core.OpsMetrics;
import com.demo.upimesh.crypto.HybridCryptoService;
import com.demo.upimesh.crypto.ServerKeyHolder;
import com.demo.upimesh.events.OutboxEventRepository;
import com.demo.upimesh.observability.MicrometerMetricsSink;
import com.demo.upimesh.observability.OutboxGauges;
import com.demo.upimesh.ratelimit.*;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.data.redis.core.StringRedisTemplate;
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
            @Value("${spring.datasource.url:}") String databaseUrl,
            @Value("${upi.crypto.provider:env}") String keyProvider) {
        SecuritySettings s = new SecuritySettings(environment, adminToken, serverPrivateKey, demoEnabled, databaseUrl, keyProvider);
        s.validate();
        return s;
    }

    /** Only when keys can change at runtime (vault): re-read them periodically so rotation needs no restart. */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = "upi.crypto.provider", havingValue = "vault")
    public KeyRefreshScheduler keyRefreshScheduler(ServerKeyHolder keys) {
        return new KeyRefreshScheduler(keys);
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

    /**
     * Application metrics. When Micrometer is present (always, with Actuator) every observation is also published
     * to the MeterRegistry, which is what Prometheus scrapes. Business code only ever sees OpsMetrics.
     */
    @Bean
    public OpsMetrics opsMetrics(ObjectProvider<MeterRegistry> registry) {
        OpsMetrics metrics = new OpsMetrics();
        MeterRegistry r = registry.getIfAvailable();
        if (r != null) metrics.setSink(new MicrometerMetricsSink(r));
        return metrics;
    }

    /**
     * Registers the outbox gauges once every singleton exists. (Declaring OutboxGauges as a MeterBinder bean would
     * make the MeterRegistry depend on JPA, and the registry is needed very early by filters and metrics.)
     */
    @Bean
    public SmartInitializingSingleton outboxGaugesRegistrar(ObjectProvider<MeterRegistry> registry,
                                                           OutboxEventRepository repo, Clock clock) {
        return () -> {
            MeterRegistry r = registry.getIfAvailable();
            if (r != null) new OutboxGauges(repo, clock).bindTo(r);
        };
    }

    /**
     * Abuse protection (rate limits + lockout).
     *
     * upi.redis.enabled=false (dev/test): in-memory, correct for ONE instance.
     * upi.redis.enabled=true  (prod): Redis holds the counters, so every instance enforces the SAME limit.
     *   Each Redis-backed component is wrapped in a Resilient* decorator: if Redis is slow or down the request
     *   is limited by the local in-memory limiter instead of failing, behind a circuit breaker.
     */
    @Bean
    public AbuseProtection abuseProtection(
            Clock clock,
            OpsMetrics metrics,
            ObjectProvider<StringRedisTemplate> redisTemplate,
            @Value("${upi.redis.enabled:false}") boolean redisEnabled,
            @Value("${upi.redis.key-prefix:upi}") String redisKeyPrefix,
            @Value("${upi.redis.circuit-cooldown-seconds:5}") long redisCooldownSeconds,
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

        RateLimiter limiter = new InMemoryRateLimiter(clock);
        FailureTracker ingestTracker = new FailureLockout(clock, ingestFailures, window, base, max);
        FailureTracker adminTracker = new FailureLockout(clock, adminFailures, window, base, max);

        StringRedisTemplate template = redisEnabled ? redisTemplate.getIfAvailable() : null;
        if (template != null) {
            RedisScriptExecutor redis = new SpringRedisScriptExecutor(template);
            Duration cooldown = Duration.ofSeconds(redisCooldownSeconds);
            Runnable fallbackUsed = () -> metrics.increment("redis.fallback_used");
            limiter = new ResilientRateLimiter(new RedisRateLimiter(redis, redisKeyPrefix), limiter,
                    clock, cooldown, fallbackUsed);
            ingestTracker = new ResilientFailureTracker(
                    new RedisFailureTracker(redis, redisKeyPrefix, "ingest", ingestFailures, window, base, max),
                    ingestTracker, clock, cooldown, fallbackUsed);
            adminTracker = new ResilientFailureTracker(
                    new RedisFailureTracker(redis, redisKeyPrefix, "admin", adminFailures, window, base, max),
                    adminTracker, clock, cooldown, fallbackUsed);
        }
        return new AbuseProtection(limiter, ingestTracker, adminTracker, ingestPerIp, adminPerIp, publicPerIp, perSender);
    }
}
