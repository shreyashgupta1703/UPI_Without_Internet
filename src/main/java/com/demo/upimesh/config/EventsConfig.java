package com.demo.upimesh.config;

import com.demo.upimesh.core.OpsMetrics;
import com.demo.upimesh.events.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

import java.time.Clock;
import java.time.Duration;

/**
 * Wiring of the event pipeline. Everything is OFF unless upi.events.enabled=true (the default for local
 * development), so a plain `./mvnw spring-boot:run` needs no Kafka and accumulates no outbox rows.
 *
 *   payment tx --(same DB transaction)--> outbox_events --relay--> Kafka --> consumer (idempotent)
 */
@Configuration
public class EventsConfig {

    // ---------------------------------------------------------------- producing side

    @Bean
    public OutboxWriter outboxWriter(@Value("${upi.events.enabled:false}") boolean enabled,
                                     OutboxEventRepository repo, ObjectMapper json, Clock clock) {
        return enabled ? new JpaOutboxWriter(repo, json, clock) : new NoopOutboxWriter();
    }

    @Bean
    @ConditionalOnProperty(name = "upi.events.enabled", havingValue = "true")
    public EventSender kafkaEventSender(KafkaTemplate<String, String> kafka,
                                        @Value("${upi.events.topic:payments.events}") String topic,
                                        @Value("${upi.events.send-timeout-ms:5000}") long timeoutMs) {
        return new KafkaEventSender(kafka, topic, timeoutMs);
    }

    @Bean
    @ConditionalOnProperty(name = "upi.events.enabled", havingValue = "true")
    public OutboxRelay outboxRelay(OutboxEventRepository repo, EventSender sender, Clock clock, OpsMetrics metrics,
                                   @Value("${upi.events.batch-size:50}") int batchSize,
                                   @Value("${upi.events.max-failed-attempts:5}") int maxFailedAttempts,
                                   @Value("${upi.events.backoff-base-seconds:2}") long backoffBase,
                                   @Value("${upi.events.backoff-max-seconds:300}") long backoffMax,
                                   @Value("${upi.events.pause-base-seconds:2}") long pauseBase,
                                   @Value("${upi.events.pause-max-seconds:60}") long pauseMax) {
        return new OutboxRelay(new JpaOutboxStore(repo), sender, clock, metrics, new OutboxRelay.Config(
                batchSize, maxFailedAttempts, Duration.ofSeconds(backoffBase), Duration.ofSeconds(backoffMax),
                Duration.ofSeconds(pauseBase), Duration.ofSeconds(pauseMax)));
    }

    @Bean
    @ConditionalOnProperty(name = "upi.events.enabled", havingValue = "true")
    public OutboxRelayService outboxRelayService(OutboxRelay relay) {
        return new OutboxRelayService(relay);
    }

    @Bean
    @ConditionalOnProperty(name = "upi.events.enabled", havingValue = "true")
    public OutboxRelayScheduler outboxRelayScheduler(OutboxRelayService service) {
        return new OutboxRelayScheduler(service);
    }

    // ---------------------------------------------------------------- consuming side

    @Bean
    public PaymentEventHandler paymentEventHandler(JdbcTemplate jdbc, OpsMetrics metrics, Clock clock) {
        return new PaymentEventHandler(new JdbcProcessedEvents(jdbc), new JdbcNotificationStore(jdbc), metrics, clock);
    }

    @Bean
    @ConditionalOnProperty(name = "upi.events.consumer-enabled", havingValue = "true")
    public PaymentEventConsumer paymentEventConsumer(PaymentEventHandler handler) {
        return new PaymentEventConsumer(handler);
    }

    /**
     * Retry transient consumer failures 3 times, 1s apart, then publish the record to "<topic>.DLT".
     * A PoisonEventException (malformed / unknown event) is never retried: it goes straight to the DLT.
     */
    @Bean
    @ConditionalOnProperty(name = "upi.events.consumer-enabled", havingValue = "true")
    public CommonErrorHandler kafkaErrorHandler(KafkaTemplate<String, String> kafka) {
        DefaultErrorHandler handler = new DefaultErrorHandler(new DeadLetterPublishingRecoverer(kafka), new FixedBackOff(1000L, 3L));
        handler.addNotRetryableExceptions(PoisonEventException.class);
        return handler;
    }

    // ---------------------------------------------------------------- topics (dev/compose convenience)

    @Bean
    @ConditionalOnProperty(name = "upi.events.create-topics", havingValue = "true")
    public NewTopic paymentEventsTopic(@Value("${upi.events.topic:payments.events}") String topic,
                                       @Value("${upi.events.topic-partitions:3}") int partitions,
                                       @Value("${upi.events.topic-replicas:1}") int replicas) {
        return TopicBuilder.name(topic).partitions(partitions).replicas(replicas).build();
    }

    @Bean
    @ConditionalOnProperty(name = "upi.events.create-topics", havingValue = "true")
    public NewTopic paymentEventsDeadLetterTopic(@Value("${upi.events.topic:payments.events}") String topic,
                                                 @Value("${upi.events.topic-replicas:1}") int replicas) {
        return TopicBuilder.name(topic + ".DLT").partitions(1).replicas(replicas).build();
    }
}
