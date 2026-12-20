package com.demo.upimesh.events;

/** One claimed outbox row, as the relay sees it. */
public record OutboxMessage(long id, String eventId, String aggregateId, String eventType,
                            String payload, int failedAttempts) {}
