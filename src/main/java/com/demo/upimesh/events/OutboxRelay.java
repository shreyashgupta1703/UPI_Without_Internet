package com.demo.upimesh.events;

import com.demo.upimesh.core.OpsMetrics;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Publishes outbox rows to the broker. Pure logic (no Spring, no Kafka client) so every branch is unit-tested.
 * The caller runs pollOnce() inside one database transaction (claim -> send -> mark).
 *
 * DELIVERY GUARANTEE: at-least-once. If the process dies after the broker acknowledged an event but before the
 * transaction marking it PUBLISHED commits, the event is sent again on the next poll. Consumers must therefore be
 * idempotent (PaymentEventHandler is, via processed_events).
 *
 * FAILURE POLICY
 *  - Broker unavailable / timeout (TransientPublishException or any unexpected RuntimeException): the event is left
 *    PENDING and NOT charged an attempt, the batch stops, and the relay pauses with exponential backoff
 *    (basePause .. maxPause). An outage of any length therefore never turns events into FAILED.
 *  - Permanent failure for one event (PermanentPublishException): the attempt is counted, the event is retried with
 *    exponential backoff, and after maxFailedAttempts it becomes FAILED (dead letter; requeue via the admin endpoint).
 *    Other events in the batch are still published, so one poison event cannot block the rest.
 *  - Error text stored is the exception CLASS name only (broker messages can contain addresses/credentials).
 */
public final class OutboxRelay {

    public record Config(int batchSize, int maxFailedAttempts, Duration baseBackoff, Duration maxBackoff,
                         Duration basePause, Duration maxPause) {}

    private final OutboxStore store;
    private final EventSender sender;
    private final Clock clock;
    private final OpsMetrics metrics;
    private final Config cfg;

    private volatile long pausedUntilMs = 0;
    private volatile int pauseLevel = 0;

    public OutboxRelay(OutboxStore store, EventSender sender, Clock clock, OpsMetrics metrics, Config cfg) {
        this.store = store;
        this.sender = sender;
        this.clock = clock;
        this.metrics = metrics;
        this.cfg = cfg;
    }

    /** @return number of events published in this poll */
    public int pollOnce() {
        long nowMs = clock.millis();
        if (nowMs < pausedUntilMs) {
            metrics.increment("outbox.paused_poll");
            return 0;
        }
        Instant now = Instant.ofEpochMilli(nowMs);
        List<OutboxMessage> batch = store.claimBatch(cfg.batchSize(), now);
        int published = 0;
        for (OutboxMessage m : batch) {
            try {
                sender.send(m);
            } catch (PermanentPublishException e) {
                handlePermanent(m, now, e);
                continue;
            } catch (RuntimeException e) {          // TransientPublishException or anything unexpected
                store.noteTransientError(m.id(), e.getClass().getSimpleName());
                metrics.increment("outbox.transient_failure");
                pauseRelay(nowMs);
                break;                               // the broker is unhealthy: stop hammering it
            }
            // Outside the try on purpose: a DATABASE failure here must propagate so the surrounding transaction
            // rolls back; the event is then simply sent again (at-least-once) rather than mistaken for a broker outage.
            store.markPublished(m.id(), now);
            metrics.increment("outbox.published");
            published++;
            pauseLevel = 0;
        }
        return published;
    }

    private void handlePermanent(OutboxMessage m, Instant now, RuntimeException e) {
        int attempts = m.failedAttempts() + 1;
        String error = e.getClass().getSimpleName();
        if (attempts >= cfg.maxFailedAttempts()) {
            store.markFailed(m.id(), attempts, error);
            metrics.increment("outbox.dead");
        } else {
            long backoffMs = Math.min(cfg.maxBackoff().toMillis(),
                    cfg.baseBackoff().toMillis() << Math.min(attempts - 1, 20));
            store.markRetry(m.id(), attempts, now.plusMillis(backoffMs), error);
            metrics.increment("outbox.permanent_failure");
        }
    }

    private void pauseRelay(long nowMs) {
        long pauseMs = Math.min(cfg.maxPause().toMillis(), cfg.basePause().toMillis() << Math.min(pauseLevel, 20));
        pausedUntilMs = nowMs + pauseMs;
        pauseLevel++;
    }
}
