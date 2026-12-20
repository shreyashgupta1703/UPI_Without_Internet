package com.demo.upimesh.events;

import com.demo.upimesh.support.TestClock;
import com.demo.upimesh.core.OpsMetrics;
import com.demo.upimesh.support.TestClock;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** The outbox relay's delivery, retry, back-off and recovery behaviour (fake store/broker, fake clock, no sleeps). */
class OutboxRelayTest {

    // ----------------------------------------------------------------------------- fakes
    static final class Row {
        final long id; final String eventId; String status = "PENDING"; int failedAttempts;
        Instant nextAttemptAt = Instant.EPOCH; String lastError;
        Row(long id) { this.id = id; this.eventId = "evt-" + id; }
    }

    static final class FakeStore implements OutboxStore {
        final Map<Long, Row> rows = new LinkedHashMap<>();
        boolean failNextMarkPublished = false;
        FakeStore(int n) { for (long i = 1; i <= n; i++) rows.put(i, new Row(i)); }

        @Override public List<OutboxMessage> claimBatch(int limit, Instant now) {
            List<OutboxMessage> out = new ArrayList<>();
            for (Row r : rows.values()) {
                if (out.size() == limit) break;
                if (r.status.equals("PENDING") && !r.nextAttemptAt.isAfter(now)) {
                    out.add(new OutboxMessage(r.id, r.eventId, "1", "PaymentSettled", "{}", r.failedAttempts));
                }
            }
            return out;
        }
        @Override public void markPublished(long id, Instant at) {
            if (failNextMarkPublished) { failNextMarkPublished = false; throw new IllegalStateException("db down"); }
            rows.get(id).status = "PUBLISHED";
        }
        @Override public void markRetry(long id, int attempts, Instant next, String error) {
            Row r = rows.get(id); r.failedAttempts = attempts; r.nextAttemptAt = next; r.lastError = error;
        }
        @Override public void markFailed(long id, int attempts, String error) {
            Row r = rows.get(id); r.failedAttempts = attempts; r.status = "FAILED"; r.lastError = error;
        }
        @Override public void noteTransientError(long id, String error) { rows.get(id).lastError = error; }
        long count(String status) { return rows.values().stream().filter(r -> r.status.equals(status)).count(); }
    }

    static final class FakeBroker implements EventSender {
        final List<String> delivered = new ArrayList<>();
        boolean down = false;
        final java.util.Set<String> poison = new java.util.HashSet<>();
        int sendAttempts = 0;
        @Override public void send(OutboxMessage m) {
            sendAttempts++;
            if (down) throw new TransientPublishException("broker unavailable: 10.0.0.5:9092 secret=hunter2");
            if (poison.contains(m.eventId())) throw new PermanentPublishException("record too large");
            delivered.add(m.eventId());
        }
    }

    private final TestClock clock = new TestClock();
    private final OpsMetrics metrics = new OpsMetrics();
    private final OutboxRelay.Config cfg = new OutboxRelay.Config(10, 3,
            Duration.ofSeconds(2), Duration.ofSeconds(60), Duration.ofSeconds(2), Duration.ofSeconds(30));

    private OutboxRelay relay(FakeStore s, FakeBroker b) { return new OutboxRelay(s, b, clock, metrics, cfg); }

    // ----------------------------------------------------------------------------- tests
    @Test
    void pending_events_are_published_in_order_and_marked() {
        FakeStore store = new FakeStore(3); FakeBroker broker = new FakeBroker();
        assertEquals(3, relay(store, broker).pollOnce());
        assertEquals(List.of("evt-1", "evt-2", "evt-3"), broker.delivered);
        assertEquals(3, store.count("PUBLISHED"));
        assertEquals(0, relay(store, broker).pollOnce(), "nothing left to publish");
    }

    @Test
    void kafka_unavailable_keeps_events_pending_and_stops_hammering_the_broker() {
        FakeStore store = new FakeStore(5); FakeBroker broker = new FakeBroker();
        broker.down = true;
        OutboxRelay relay = relay(store, broker);
        assertEquals(0, relay.pollOnce());
        assertEquals(1, broker.sendAttempts, "the batch stops at the first failure");
        assertEquals(5, store.count("PENDING"));
        assertEquals(0, store.rows.get(1L).failedAttempts, "an outage does not consume the event's attempts");
        assertEquals("TransientPublishException", store.rows.get(1L).lastError, "only the class name is stored");
        assertFalse(store.rows.get(1L).lastError.contains("hunter2"));
    }

    @Test
    void while_paused_the_relay_does_not_call_the_broker_then_backs_off_exponentially_and_recovers() {
        FakeStore store = new FakeStore(2); FakeBroker broker = new FakeBroker();
        broker.down = true;
        OutboxRelay relay = relay(store, broker);
        relay.pollOnce();                                  // fails, pause 2s
        relay.pollOnce(); relay.pollOnce();
        assertEquals(1, broker.sendAttempts, "paused: no calls");
        clock.advance(Duration.ofSeconds(2));
        relay.pollOnce();                                  // fails again, pause 4s
        assertEquals(2, broker.sendAttempts);
        clock.advance(Duration.ofSeconds(3));
        relay.pollOnce();
        assertEquals(2, broker.sendAttempts, "second pause is longer (4s)");
        clock.advance(Duration.ofSeconds(1));
        broker.down = false;                               // Kafka is back
        assertEquals(2, relay.pollOnce());
        assertEquals(2, store.count("PUBLISHED"), "nothing was lost during the outage");
        assertEquals(0, store.count("FAILED"));
    }

    @Test
    void an_outage_of_any_length_never_turns_events_into_failed() {
        FakeStore store = new FakeStore(3); FakeBroker broker = new FakeBroker();
        broker.down = true;
        OutboxRelay relay = relay(store, broker);
        for (int i = 0; i < 500; i++) { relay.pollOnce(); clock.advance(Duration.ofSeconds(31)); }
        assertEquals(3, store.count("PENDING"));
        assertEquals(0, store.count("FAILED"));
        broker.down = false;
        assertEquals(3, relay.pollOnce());
    }

    @Test
    void a_poison_event_is_retried_with_backoff_then_dead_lettered_without_blocking_the_others() {
        FakeStore store = new FakeStore(3); FakeBroker broker = new FakeBroker();
        broker.poison.add("evt-1");
        OutboxRelay relay = relay(store, broker);

        assertEquals(2, relay.pollOnce(), "events 2 and 3 are published despite event 1 failing");
        assertEquals(1, store.rows.get(1L).failedAttempts);
        assertEquals(Instant.ofEpochMilli(clock.millis()).plusSeconds(2), store.rows.get(1L).nextAttemptAt);

        relay.pollOnce();
        assertEquals(1, store.rows.get(1L).failedAttempts, "not due yet: not retried");
        clock.advance(Duration.ofSeconds(2));
        relay.pollOnce();
        assertEquals(2, store.rows.get(1L).failedAttempts);
        assertEquals(Instant.ofEpochMilli(clock.millis()).plusSeconds(4), store.rows.get(1L).nextAttemptAt, "backoff doubles");
        clock.advance(Duration.ofSeconds(4));
        relay.pollOnce();
        assertEquals("FAILED", store.rows.get(1L).status, "max attempts reached: dead-lettered");
        assertEquals(2, store.count("PUBLISHED"));
        int attempts = broker.sendAttempts;
        clock.advance(Duration.ofHours(1));
        relay.pollOnce();
        assertEquals(attempts, broker.sendAttempts, "FAILED events are never retried automatically");
    }

    @Test
    void a_database_failure_while_marking_published_causes_a_redelivery_not_a_loss() {
        FakeStore store = new FakeStore(1); FakeBroker broker = new FakeBroker();
        OutboxRelay relay = relay(store, broker);
        store.failNextMarkPublished = true;
        assertThrows(IllegalStateException.class, relay::pollOnce, "propagates, so the real transaction rolls back");
        assertEquals("PENDING", store.rows.get(1L).status, "the row is still pending after the rollback");
        assertEquals(List.of("evt-1"), broker.delivered, "but the broker already has it...");

        assertEquals(1, relay.pollOnce());
        assertEquals(List.of("evt-1", "evt-1"), broker.delivered, "...so it is delivered AGAIN: at-least-once, consumers must dedupe");
        assertEquals("PUBLISHED", store.rows.get(1L).status);
    }

    @Test
    void an_unexpected_exception_is_treated_as_an_outage_not_as_data_loss() {
        FakeStore store = new FakeStore(2);
        EventSender weird = m -> { throw new NullPointerException("bug"); };
        OutboxRelay relay = new OutboxRelay(store, weird, clock, metrics, cfg);
        relay.pollOnce();
        assertEquals(2, store.count("PENDING"));
        assertEquals(0, store.count("FAILED"));
    }

    @Test
    void metrics_record_what_happened() {
        FakeStore store = new FakeStore(2); FakeBroker broker = new FakeBroker();
        relay(store, broker).pollOnce();
        assertEquals(2L, metrics.snapshot().get("outbox.published"));
        broker.down = true;
        FakeStore s2 = new FakeStore(1);
        relay(s2, broker).pollOnce();
        assertEquals(1L, metrics.snapshot().get("outbox.transient_failure"));
    }
}
