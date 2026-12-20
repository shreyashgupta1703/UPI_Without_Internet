package com.demo.upimesh.events;

import com.demo.upimesh.model.Transaction;

import java.time.Instant;
import java.util.UUID;

/**
 * The integration event published when a payment reaches a terminal state.
 *
 * Deliberately small and free of secrets: no ciphertext, no signature, no keys, no packet hash. It does contain
 * the two account ids (VPAs) and the amount because a notification consumer needs them. Treat the topic as
 * containing personal data: restrict access with Kafka ACLs and encrypt in transit (see README).
 * The eventId is the consumer's idempotency key and is also stored in outbox_events.event_id.
 */
public record PaymentEvent(String eventId, String eventType, String occurredAt, long transactionId,
                           String senderVpa, String receiverVpa, String amount, String status,
                           String failureReason) {

    public static final String SETTLED = "PaymentSettled";
    public static final String REJECTED = "PaymentRejected";

    public static PaymentEvent of(String eventType, Transaction tx) {
        return new PaymentEvent(UUID.randomUUID().toString(), eventType, Instant.now().toString(),
                tx.getId(), tx.getSenderVpa(), tx.getReceiverVpa(), tx.getAmount().toPlainString(),
                tx.getStatus().name(), tx.getFailureReason());
    }
}
