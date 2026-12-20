package com.demo.upimesh.events;

import com.demo.upimesh.core.Masking;
import com.demo.upimesh.core.OpsMetrics;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.regex.Pattern;

/**
 * Idempotent consumer. Kafka (like any at-least-once channel) may deliver an event twice: after a producer
 * retry, after the relay re-sends because its commit failed, after a consumer rebalance. Handling an event must
 * therefore be a no-op the second time.
 *
 * Mechanism: the side effect (notifications) and the "processed" marker are written in ONE database
 * transaction, and the marker has a primary key (consumer, event_id).
 *   - duplicate delivered later  -> alreadyProcessed() is true -> skipped
 *   - two copies handled at once -> the second marker insert violates the primary key -> that transaction rolls
 *                                   back (including its notifications) and the retry takes the skip path
 *   - the side effect throws     -> nothing is marked, the transaction rolls back, the event is retried / dead-lettered
 */
public class PaymentEventHandler {

    public static final String CONSUMER = "notifications";
    private static final Pattern REASON = Pattern.compile("^[A-Z_]{1,64}$");

    private final ProcessedEvents processed;
    private final NotificationStore notifications;
    private final OpsMetrics metrics;
    private final Clock clock;
    private final ObjectMapper json = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    public PaymentEventHandler(ProcessedEvents processed, NotificationStore notifications,
                               OpsMetrics metrics, Clock clock) {
        this.processed = processed;
        this.notifications = notifications;
        this.metrics = metrics;
        this.clock = clock;
    }

    @Transactional
    public void handle(String payloadJson) {
        PaymentEvent e = parse(payloadJson);
        if (processed.alreadyProcessed(CONSUMER, e.eventId())) {
            metrics.increment("consumer.duplicate");
            return;
        }
        var now = clock.instant();
        switch (e.eventType()) {
            case PaymentEvent.SETTLED -> {
                notifications.save(new Notification(e.eventId(), e.receiverVpa(), "MONEY_RECEIVED",
                        "You received Rs " + e.amount() + " from " + Masking.maskVpa(e.senderVpa())), now);
                notifications.save(new Notification(e.eventId(), e.senderVpa(), "MONEY_SENT",
                        "You paid Rs " + e.amount() + " to " + Masking.maskVpa(e.receiverVpa())), now);
            }
            case PaymentEvent.REJECTED -> {
                String reason = e.failureReason() != null && REASON.matcher(e.failureReason()).matches()
                        ? e.failureReason() : "UNKNOWN";
                notifications.save(new Notification(e.eventId(), e.senderVpa(), "PAYMENT_DECLINED",
                        "Your payment of Rs " + e.amount() + " to " + Masking.maskVpa(e.receiverVpa())
                                + " was declined (" + reason + ")"), now);
            }
            default -> {
                metrics.increment("consumer.poison");
                throw new PoisonEventException("unknown event type");
            }
        }
        processed.markProcessed(CONSUMER, e.eventId(), now);   // last: it is the commit point of the logical work
        metrics.increment("consumer.processed");
    }

    private PaymentEvent parse(String payloadJson) {
        try {
            PaymentEvent e = json.readValue(payloadJson, PaymentEvent.class);
            if (e == null || e.eventId() == null || e.eventId().length() != 36 || e.eventType() == null
                    || e.senderVpa() == null || e.receiverVpa() == null || e.amount() == null) {
                throw new PoisonEventException("missing fields");
            }
            return e;
        } catch (PoisonEventException e) {
            metrics.increment("consumer.poison");
            throw e;
        } catch (Exception e) {
            metrics.increment("consumer.poison");
            throw new PoisonEventException("unparseable payload");
        }
    }
}
