package com.demo.upimesh.events;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;

/**
 * Writes the outbox row through the caller's JPA transaction.
 *
 * Propagation.MANDATORY is the whole point: outside a transaction this throws instead of silently opening its
 * own, so it is impossible to write an event that is not atomic with the state change it describes.
 */
public class JpaOutboxWriter implements OutboxWriter {

    private static final int MAX_PAYLOAD = 4000;

    private final OutboxEventRepository repo;
    private final ObjectMapper json;
    private final Clock clock;

    public JpaOutboxWriter(OutboxEventRepository repo, ObjectMapper json, Clock clock) {
        this.repo = repo;
        this.json = json;
        this.clock = clock;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void write(PaymentEvent event) {
        String payload;
        try {
            payload = json.writeValueAsString(event);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("event could not be serialised");
        }
        if (payload.length() > MAX_PAYLOAD) {
            throw new IllegalStateException("event payload too large");
        }
        repo.save(new OutboxEvent(event.eventId(), "PAYMENT", String.valueOf(event.transactionId()),
                event.eventType(), payload, clock.instant()));
    }
}
