package com.demo.upimesh;

import com.demo.upimesh.events.*;
import com.demo.upimesh.model.*;
import com.demo.upimesh.service.BridgeIngestionService;
import com.demo.upimesh.service.BridgeIngestionService.IngestResult;
import com.demo.upimesh.service.DemoService;
import com.demo.upimesh.support.KafkaTestSupport;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static com.demo.upimesh.TestFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The real pipeline against a REAL Kafka broker (Testcontainers): payment -> outbox -> relay -> Kafka ->
 * consumer -> database, plus duplicate delivery and the dead-letter topic. Skipped without Docker/Kafka.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:kafka_e2e;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
        "upi.events.enabled=true",
        "upi.events.consumer-enabled=true",
        "upi.events.create-topics=true",
        "upi.events.poll-interval-ms=3600000",
        "upi.events.topic=payments.events"})
@EnabledIf("com.demo.upimesh.support.KafkaTestSupport#isAvailable")
class KafkaEndToEndTest {

    @DynamicPropertySource
    static void kafka(DynamicPropertyRegistry registry) {
        registry.add("spring.kafka.bootstrap-servers", KafkaTestSupport::bootstrapServers);
    }

    /** Collects whatever lands on the dead-letter topic. */
    static class DeadLetters {
        final List<String> payloads = new CopyOnWriteArrayList<>();
        @KafkaListener(topics = "payments.events.DLT", groupId = "e2e-dlt-collector")
        void onDeadLetter(ConsumerRecord<String, String> r) { payloads.add(r.value()); }
    }

    @TestConfiguration
    static class Config {
        @Bean DeadLetters deadLetters() { return new DeadLetters(); }
    }

    @Autowired private DemoService demo;
    @Autowired private BridgeIngestionService bridge;
    @Autowired private OutboxEventRepository outboxRepo;
    @Autowired private OutboxRelayService relay;
    @Autowired private KafkaTemplate<String, String> kafka;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private DeadLetters deadLetters;

    private int notifications(String eventId) {
        Integer n = jdbc.queryForObject("select count(*) from payment_notifications where event_id = ?", Integer.class, eventId);
        return n == null ? 0 : n;
    }

    private int processed(String eventId) {
        Integer n = jdbc.queryForObject("select count(*) from processed_events where event_id = ?", Integer.class, eventId);
        return n == null ? 0 : n;
    }

    @Test
    void payment_to_outbox_to_kafka_to_consumer_end_to_end_then_duplicates_are_ignored() throws Exception {
        Account a = newAccount(demo, "alice", "1000.00"), b = newAccount(demo, "bob", "0.00");
        IngestResult r = bridge.ingest(demo.createPacket(a.getVpa(), b.getVpa(), new BigDecimal("100.00"), null, 5), "bridge-1", 1);
        OutboxEvent event = outboxRepo.findAll().stream()
                .filter(e -> e.getAggregateId().equals(String.valueOf(r.transactionId()))).findFirst().orElseThrow();

        assertTrue(eventually(Duration.ofSeconds(60), () -> { relay.pollOnce(); return outboxRepo.findById(event.getId()).orElseThrow().getStatus() == OutboxStatus.PUBLISHED; }),
                "the relay publishes the event to the real broker");
        assertTrue(eventually(Duration.ofSeconds(60), () -> notifications(event.getEventId()) == 2),
                "the consumer turned it into two notifications");

        // Duplicate delivery: the same event again, then a sentinel event with the SAME key (same partition => ordered).
        String key = event.getAggregateId();
        kafka.send("payments.events", key, event.getPayload());
        kafka.send("payments.events", key, event.getPayload());
        String sentinelId = java.util.UUID.randomUUID().toString();
        String sentinel = event.getPayload().replace(event.getEventId(), sentinelId);
        kafka.send("payments.events", key, sentinel);
        assertTrue(eventually(Duration.ofSeconds(60), () -> processed(sentinelId) == 1), "the sentinel was consumed after the duplicates");
        assertEquals(2, notifications(event.getEventId()), "duplicates caused no extra side effects");
        assertEquals(1, processed(event.getEventId()));
    }

    @Test
    void a_poison_message_goes_to_the_dead_letter_topic_without_blocking_the_partition() throws Exception {
        kafka.send("payments.events", "poison-key", "this is not json");
        assertTrue(eventually(Duration.ofSeconds(60), () -> deadLetters.payloads.contains("this is not json")),
                "malformed events are dead-lettered, not retried forever");
    }
}
