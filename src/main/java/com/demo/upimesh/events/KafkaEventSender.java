package com.demo.upimesh.events;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.SerializationException;
import org.springframework.kafka.core.KafkaTemplate;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Publishes one event to Kafka and WAITS for the broker's acknowledgement (acks=all, idempotent producer).
 * The wait is bounded, so an unreachable broker costs at most `timeoutMs` per poll, not an indefinite stall.
 * The message key is the payment id: all events of one payment go to the same partition, in order.
 */
public class KafkaEventSender implements EventSender {

    private final KafkaTemplate<String, String> kafka;
    private final String topic;
    private final long timeoutMs;

    public KafkaEventSender(KafkaTemplate<String, String> kafka, String topic, long timeoutMs) {
        this.kafka = kafka;
        this.topic = topic;
        this.timeoutMs = timeoutMs;
    }

    @Override
    public void send(OutboxMessage m) {
        ProducerRecord<String, String> record = new ProducerRecord<>(topic, m.aggregateId(), m.payload());
        record.headers().add("event-id", m.eventId().getBytes(StandardCharsets.UTF_8));
        record.headers().add("event-type", m.eventType().getBytes(StandardCharsets.UTF_8));
        try {
            kafka.send(record).get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TransientPublishException("interrupted");
        } catch (TimeoutException e) {
            throw new TransientPublishException("broker did not acknowledge in time");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RecordTooLargeException || cause instanceof SerializationException) {
                throw new PermanentPublishException("event can never be published");
            }
            throw new TransientPublishException("broker unavailable");   // incl. unknown topic, auth, network
        }
    }
}
