package com.demo.upimesh.events;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;

/**
 * Kafka entry point of the demo consumer ("notification service"). All logic and idempotency live in
 * PaymentEventHandler. Failures propagate to the container's DefaultErrorHandler: transient errors are retried,
 * PoisonEventException goes straight to the dead-letter topic (see EventsConfig).
 */
public class PaymentEventConsumer {

    private final PaymentEventHandler handler;

    public PaymentEventConsumer(PaymentEventHandler handler) {
        this.handler = handler;
    }

    @KafkaListener(topics = "${upi.events.topic:payments.events}", groupId = "${upi.events.consumer-group:upi-notifications}")
    public void onMessage(ConsumerRecord<String, String> record) {
        handler.handle(record.value());
    }
}
