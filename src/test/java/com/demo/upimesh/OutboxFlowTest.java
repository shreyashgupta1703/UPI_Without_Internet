package com.demo.upimesh;

import com.demo.upimesh.events.*;
import com.demo.upimesh.model.*;
import com.demo.upimesh.service.BridgeIngestionService;
import com.demo.upimesh.service.BridgeIngestionService.IngestResult;
import com.demo.upimesh.service.DemoService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static com.demo.upimesh.TestFixtures.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;

/**
 * Transactional outbox, relay and idempotent consumer with the REAL Spring wiring and a REAL database, but a
 * controllable fake instead of Kafka (the real broker is covered by KafkaEndToEndTest).
 * The scheduler is effectively disabled (huge poll interval): tests call pollOnce() themselves.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:outbox_flow;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
        "upi.events.enabled=true",
        "upi.events.poll-interval-ms=3600000",
        "upi.events.pause-base-seconds=1",
        "upi.events.pause-max-seconds=1"})
class OutboxFlowTest {

    /** Stands in for Kafka: can be switched off to simulate an outage. */
    static class ControllableSender implements EventSender {
        volatile boolean down = false;
        final AtomicInteger attempts = new AtomicInteger();
        final List<String> delivered = new CopyOnWriteArrayList<>();
        @Override public void send(OutboxMessage m) {
            attempts.incrementAndGet();
            if (down) throw new TransientPublishException("broker unavailable");
            delivered.add(m.eventId());
        }
    }

    @TestConfiguration
    static class Config {
        @Bean @Primary ControllableSender controllableSender() { return new ControllableSender(); }
    }

    @Autowired private DemoService demo;
    @Autowired private BridgeIngestionService bridge;
    @Autowired private AccountRepository accounts;
    @Autowired private TransactionRepository txs;
    @Autowired private OutboxEventRepository outboxRepo;
    @Autowired private OutboxRelayService relayService;
    @Autowired private OutboxAdminController admin;
    @Autowired private PaymentEventHandler consumer;
    @Autowired private ControllableSender sender;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @SpyBean private OutboxWriter outboxWriter;

    private IngestResult send(MeshPacket p) { return bridge.ingest(p, "bridge-1", 1); }

    private List<OutboxEvent> eventsOf(IngestResult r) {
        return outboxRepo.findAll().stream().filter(e -> e.getAggregateId().equals(String.valueOf(r.transactionId()))).toList();
    }

    @Test
    void a_settled_payment_creates_exactly_one_pending_event_in_the_same_transaction() throws Exception {
        Account a = newAccount(demo, "alice", "1000.00"), b = newAccount(demo, "bob", "0.00");
        MeshPacket p = demo.createPacket(a.getVpa(), b.getVpa(), new BigDecimal("100.00"), null, 5);
        IngestResult r = send(p);

        List<OutboxEvent> events = eventsOf(r);
        assertEquals(1, events.size());
        OutboxEvent e = events.get(0);
        assertEquals(OutboxStatus.PENDING, e.getStatus());
        assertEquals("PaymentSettled", e.getEventType());
        assertEquals(PaymentEvent.SETTLED, json.readValue(e.getPayload(), PaymentEvent.class).eventType());
        assertFalse(e.getPayload().contains(p.getCiphertext()), "the event never carries the packet");
    }

    @Test
    void a_rejected_payment_creates_a_PaymentRejected_event_and_duplicates_create_none() {
        Account a = newAccount(demo, "alice", "5.00"), b = newAccount(demo, "bob", "0.00");
        MeshPacket p = demo.createPacket(a.getVpa(), b.getVpa(), new BigDecimal("100.00"), null, 5);
        IngestResult r = send(p);
        send(p); send(p);
        List<OutboxEvent> events = eventsOf(r);
        assertEquals(1, events.size(), "retries of the same payment must not multiply events");
        assertEquals("PaymentRejected", events.get(0).getEventType());
    }

    @Test
    void kafka_down_does_not_affect_the_committed_payment_and_the_event_waits_in_the_outbox() throws Exception {
        sender.down = true;
        Account a = newAccount(demo, "alice", "1000.00"), b = newAccount(demo, "bob", "0.00");
        IngestResult r = send(demo.createPacket(a.getVpa(), b.getVpa(), new BigDecimal("100.00"), null, 5));

        assertEquals("SETTLED", r.outcome(), "Kafka is not on the payment path");
        assertEquals(new BigDecimal("900.00"), balanceOf(accounts, a.getVpa()));

        relayService.pollOnce();                                        // broker unavailable
        OutboxEvent e = eventsOf(r).get(0);
        assertEquals(OutboxStatus.PENDING, e.getStatus(), "the event is retained, not lost");
        assertEquals(0, e.getFailedAttempts(), "an outage is not counted against the event");

        sender.down = false;                                            // Kafka returns
        assertTrue(eventually(Duration.ofSeconds(10), () -> {
            relayService.pollOnce();
            return eventsOf(r).get(0).getStatus() == OutboxStatus.PUBLISHED;
        }), "the retained event is published after recovery");
        assertTrue(sender.delivered.contains(e.getEventId()));
    }

    @Test
    void the_relay_pauses_after_a_failure_instead_of_hammering_the_broker() {
        Account a = newAccount(demo, "alice", "1000.00"), b = newAccount(demo, "bob", "0.00");
        send(demo.createPacket(a.getVpa(), b.getVpa(), new BigDecimal("10.00"), null, 5));
        sender.down = true;
        relayService.pollOnce();
        int after = sender.attempts.get();
        relayService.pollOnce(); relayService.pollOnce(); relayService.pollOnce();
        assertEquals(after, sender.attempts.get(), "no broker calls while the relay is paused");
        sender.down = false;
    }

    @Test
    void a_failure_writing_the_outbox_row_rolls_back_the_payment_and_the_retry_succeeds() {
        Account a = newAccount(demo, "alice", "1000.00"), b = newAccount(demo, "bob", "0.00");
        MeshPacket p = demo.createPacket(a.getVpa(), b.getVpa(), new BigDecimal("300.00"), null, 5);
        Mockito.doThrow(new IllegalStateException("outbox table unavailable")).when(outboxWriter).write(any());

        IngestResult failed = send(p);

        assertEquals("ERROR", failed.outcome());
        assertEquals(new BigDecimal("1000.00"), balanceOf(accounts, a.getVpa()), "debit rolled back with the failed outbox write");
        assertEquals(new BigDecimal("0.00"), balanceOf(accounts, b.getVpa()));
        assertTrue(txs.findByPacketHash(failed.packetHash()).isEmpty());

        Mockito.reset(outboxWriter);
        assertEquals("SETTLED", send(p).outcome());
    }

    @Test
    void duplicate_delivery_to_the_consumer_applies_the_side_effect_once() throws Exception {
        Account a = newAccount(demo, "alice", "1000.00"), b = newAccount(demo, "bob", "0.00");
        IngestResult r = send(demo.createPacket(a.getVpa(), b.getVpa(), new BigDecimal("100.00"), null, 5));
        OutboxEvent e = eventsOf(r).get(0);

        consumer.handle(e.getPayload());
        consumer.handle(e.getPayload());   // Kafka redelivers the same event
        consumer.handle(e.getPayload());

        assertEquals(2, jdbc.queryForObject("select count(*) from payment_notifications where event_id = ?", Integer.class, e.getEventId()));
        assertEquals(1, jdbc.queryForObject("select count(*) from processed_events where event_id = ?", Integer.class, e.getEventId()));
    }

    @Test
    void a_consumer_failure_rolls_back_its_work_and_marks_nothing_as_processed() throws Exception {
        Account a = newAccount(demo, "alice", "10.00");
        String eventId = java.util.UUID.randomUUID().toString();
        // receiver does not exist => the notification insert violates its foreign key => the handler fails
        PaymentEvent bad = new PaymentEvent(eventId, PaymentEvent.SETTLED, "2026-01-01T00:00:00Z", 1L,
                a.getVpa(), "ghost@demo", "1.00", "SETTLED", null);
        assertThrows(DataIntegrityViolationException.class, () -> consumer.handle(json.writeValueAsString(bad)));
        assertEquals(0, jdbc.queryForObject("select count(*) from processed_events where event_id = ?", Integer.class, eventId),
                "not marked: Kafka will redeliver it");
        assertEquals(0, jdbc.queryForObject("select count(*) from payment_notifications where event_id = ?", Integer.class, eventId));
    }

    @Test
    void dead_lettered_events_can_be_requeued_by_an_operator() {
        jdbc.update("insert into outbox_events(event_id, aggregate_type, aggregate_id, event_type, payload, status, failed_attempts, "
                + "next_attempt_at, created_at, last_error) values (?, 'PAYMENT', '1', 'PaymentSettled', '{}', 'FAILED', 5, "
                + "current_timestamp, current_timestamp, 'PermanentPublishException')", java.util.UUID.randomUUID().toString());
        long failedBefore = (Long) admin.status().get("failed");
        assertTrue(failedBefore >= 1);
        assertTrue((Integer) admin.requeueFailed().get("requeued") >= 1);
        assertEquals(0L, admin.status().get("failed"));
    }
}
