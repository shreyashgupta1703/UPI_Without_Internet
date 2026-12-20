package com.demo.upimesh.observability;

import com.demo.upimesh.events.OutboxEventRepository;
import com.demo.upimesh.events.OutboxStatus;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;

import java.time.Clock;
import java.time.Duration;

/**
 * Outbox health as gauges, evaluated when Prometheus scrapes (one cheap indexed query each):
 *   upi_outbox_pending                 events waiting to be published
 *   upi_outbox_failed                  dead-lettered events (needs an operator)
 *   upi_outbox_oldest_pending_seconds  publishing lag: alert when this keeps growing (Kafka down / relay stuck)
 * A database error yields NaN instead of an exception, so a scrape never breaks.
 */
public class OutboxGauges implements MeterBinder {

    private final OutboxEventRepository repo;
    private final Clock clock;

    public OutboxGauges(OutboxEventRepository repo, Clock clock) {
        this.repo = repo;
        this.clock = clock;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        Gauge.builder("upi.outbox.pending", () -> safe(() -> (double) repo.countByStatus(OutboxStatus.PENDING)))
                .description("Outbox events waiting to be published").register(registry);
        Gauge.builder("upi.outbox.failed", () -> safe(() -> (double) repo.countByStatus(OutboxStatus.FAILED)))
                .description("Dead-lettered outbox events").register(registry);
        Gauge.builder("upi.outbox.oldest.pending.seconds", () -> safe(() -> repo.oldestCreatedAt(OutboxStatus.PENDING)
                        .map(t -> (double) Duration.between(t, clock.instant()).toSeconds()).orElse(0.0)))
                .description("Age of the oldest unpublished event").register(registry);
    }

    private static double safe(java.util.function.Supplier<Double> s) {
        try { return s.get(); } catch (RuntimeException e) { return Double.NaN; }
    }
}
