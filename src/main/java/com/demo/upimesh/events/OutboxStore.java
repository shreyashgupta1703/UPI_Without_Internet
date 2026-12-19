package com.demo.upimesh.events;

import java.time.Instant;
import java.util.List;

/** Persistence needed by the relay. The relay calls all methods inside ONE database transaction. */
public interface OutboxStore {
    /** Locks up to `limit` due PENDING rows (SELECT ... FOR UPDATE SKIP LOCKED) in id order. */
    List<OutboxMessage> claimBatch(int limit, Instant now);
    void markPublished(long id, Instant at);
    void markRetry(long id, int failedAttempts, Instant nextAttemptAt, String error);
    void markFailed(long id, int failedAttempts, String error);
    void noteTransientError(long id, String error);
}
