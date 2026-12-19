package com.demo.upimesh.events;

import com.demo.upimesh.support.TestClock;
import com.demo.upimesh.core.OpsMetrics;
import com.demo.upimesh.support.TestClock;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class PaymentEventHandlerTest {

    static final class FakeProcessed implements ProcessedEvents {
        final Set<String> done = new HashSet<>();
        @Override public boolean alreadyProcessed(String c, String id) { return done.contains(c + "|" + id); }
        @Override public void markProcessed(String c, String id, Instant at) {
            if (!done.add(c + "|" + id)) throw new IllegalStateException("primary key violation");
        }
    }
    static final class FakeNotifications implements NotificationStore {
        final List<Notification> saved = new ArrayList<>();
        boolean failing = false;
        @Override public void save(Notification n, Instant at) {
            if (failing) throw new IllegalStateException("notification service down");
            saved.add(n);
        }
    }

    private final FakeProcessed processed = new FakeProcessed();
    private final FakeNotifications notifications = new FakeNotifications();
    private final OpsMetrics metrics = new OpsMetrics();
    private final PaymentEventHandler handler =
            new PaymentEventHandler(processed, notifications, metrics, new TestClock());

    private static final String EVENT_ID = "11111111-2222-3333-4444-555555555555";

    private static String settled(String eventId) {
        return "{\"eventId\":\"" + eventId + "\",\"eventType\":\"PaymentSettled\",\"occurredAt\":\"2026-01-01T00:00:00Z\","
                + "\"transactionId\":7,\"senderVpa\":\"alice@demo\",\"receiverVpa\":\"bob@demo\",\"amount\":\"100.00\","
                + "\"status\":\"SETTLED\",\"failureReason\":null}";
    }

    @Test
    void a_settled_payment_notifies_both_parties_with_masked_counterparties() {
        handler.handle(settled(EVENT_ID));
        assertEquals(2, notifications.saved.size());
        Notification received = notifications.saved.get(0);
        assertEquals("bob@demo", received.recipientVpa());
        assertTrue(received.message().contains("a***e@demo"), received.message());
        assertFalse(received.message().contains("alice@demo"), "personal data is masked in message text");
        assertTrue(processed.alreadyProcessed(PaymentEventHandler.CONSUMER, EVENT_ID));
    }

    @Test
    void duplicate_delivery_is_a_no_op() {
        handler.handle(settled(EVENT_ID));
        handler.handle(settled(EVENT_ID));
        handler.handle(settled(EVENT_ID));
        assertEquals(2, notifications.saved.size(), "side effects applied once");
        assertEquals(2L, metrics.snapshot().get("consumer.duplicate"));
        assertEquals(1L, metrics.snapshot().get("consumer.processed"));
    }

    @Test
    void different_events_are_independent() {
        handler.handle(settled(EVENT_ID));
        handler.handle(settled("99999999-2222-3333-4444-555555555555"));
        assertEquals(4, notifications.saved.size());
    }

    @Test
    void a_rejected_payment_notifies_the_sender_with_a_sanitised_reason() {
        handler.handle(settled(EVENT_ID).replace("PaymentSettled", "PaymentRejected").replace("SETTLED", "REJECTED")
                .replace("\"failureReason\":null", "\"failureReason\":\"INSUFFICIENT_FUNDS\""));
        assertEquals(1, notifications.saved.size());
        assertEquals("alice@demo", notifications.saved.get(0).recipientVpa());
        assertTrue(notifications.saved.get(0).message().contains("INSUFFICIENT_FUNDS"));

        PaymentEventHandler h2 = new PaymentEventHandler(new FakeProcessed(), notifications, metrics, new TestClock());
        h2.handle(settled("aaaaaaaa-2222-3333-4444-555555555555").replace("PaymentSettled", "PaymentRejected")
                .replace("\"failureReason\":null", "\"failureReason\":\"x<script>alert(1)</script>\""));
        assertTrue(notifications.saved.get(1).message().contains("(UNKNOWN)"), "untrusted text never reaches a message");
    }

    @Test
    void consumer_failure_marks_nothing_so_the_redelivery_is_processed_exactly_once() {
        notifications.failing = true;
        assertThrows(IllegalStateException.class, () -> handler.handle(settled(EVENT_ID)));
        assertFalse(processed.alreadyProcessed(PaymentEventHandler.CONSUMER, EVENT_ID), "not marked: it must be retried");
        assertTrue(notifications.saved.isEmpty());

        notifications.failing = false;                       // the downstream service recovered; Kafka redelivers
        handler.handle(settled(EVENT_ID));
        assertEquals(2, notifications.saved.size());
        handler.handle(settled(EVENT_ID));
        assertEquals(2, notifications.saved.size());
    }

    @Test
    void poison_events_are_rejected_without_side_effects() {
        for (String bad : new String[]{"not json", "{}", "{\"eventId\":\"short\"}",
                settled(EVENT_ID).replace("PaymentSettled", "SomethingElse"), settled(EVENT_ID).replace("\"amount\":\"100.00\",", "")}) {
            assertThrows(PoisonEventException.class, () -> handler.handle(bad), bad);
        }
        assertTrue(notifications.saved.isEmpty());
        assertFalse(processed.alreadyProcessed(PaymentEventHandler.CONSUMER, EVENT_ID));
        assertEquals(5L, metrics.snapshot().get("consumer.poison"));
    }
}
