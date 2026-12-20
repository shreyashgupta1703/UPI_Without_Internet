package com.demo.upimesh.events;

import java.time.Instant;

/** Per-consumer record of event ids already handled (table processed_events, PRIMARY KEY (consumer, event_id)). */
public interface ProcessedEvents {
    boolean alreadyProcessed(String consumer, String eventId);
    /** Throws if the pair already exists (primary key), which makes a concurrent duplicate roll back. */
    void markProcessed(String consumer, String eventId, Instant at);
}
