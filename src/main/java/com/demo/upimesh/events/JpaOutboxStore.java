package com.demo.upimesh.events;

import java.time.Instant;
import java.util.List;

/** OutboxStore on top of Spring Data. Every method must be called inside the relay's single transaction. */
public class JpaOutboxStore implements OutboxStore {

    private final OutboxEventRepository repo;

    public JpaOutboxStore(OutboxEventRepository repo) {
        this.repo = repo;
    }

    @Override
    public List<OutboxMessage> claimBatch(int limit, Instant now) {
        return repo.claim(now, limit).stream()
                .map(e -> new OutboxMessage(e.getId(), e.getEventId(), e.getAggregateId(), e.getEventType(),
                        e.getPayload(), e.getFailedAttempts()))
                .toList();
    }

    @Override public void markPublished(long id, Instant at) { repo.markPublished(id, OutboxStatus.PUBLISHED, at); }
    @Override public void markRetry(long id, int failedAttempts, Instant next, String error) { repo.markRetry(id, failedAttempts, next, error); }
    @Override public void markFailed(long id, int failedAttempts, String error) { repo.markFailed(id, OutboxStatus.FAILED, failedAttempts, error); }
    @Override public void noteTransientError(long id, String error) { repo.noteError(id, error); }
}
