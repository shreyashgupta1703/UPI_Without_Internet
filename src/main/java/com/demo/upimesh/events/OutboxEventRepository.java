package com.demo.upimesh.events;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface OutboxEventRepository extends JpaRepository<OutboxEvent, Long> {

    /**
     * Locks the next due rows. SKIP LOCKED lets several application instances run the relay at the same time:
     * each one gets different rows and none waits for another. (Verified on H2 and PostgreSQL by the
     * ledger contract tests.) Must run inside a transaction.
     */
    @Query(value = "SELECT * FROM outbox_events WHERE status = 'PENDING' AND next_attempt_at <= :now "
            + "ORDER BY id LIMIT :limit FOR UPDATE SKIP LOCKED", nativeQuery = true)
    List<OutboxEvent> claim(@Param("now") Instant now, @Param("limit") int limit);

    @Modifying
    @Query("update OutboxEvent e set e.status = :status, e.publishedAt = :at, e.lastError = null where e.id = :id")
    int markPublished(@Param("id") long id, @Param("status") OutboxStatus status, @Param("at") Instant at);

    @Modifying
    @Query("update OutboxEvent e set e.failedAttempts = :attempts, e.nextAttemptAt = :next, e.lastError = :error where e.id = :id")
    int markRetry(@Param("id") long id, @Param("attempts") int attempts, @Param("next") Instant next, @Param("error") String error);

    @Modifying
    @Query("update OutboxEvent e set e.status = :status, e.failedAttempts = :attempts, e.lastError = :error where e.id = :id")
    int markFailed(@Param("id") long id, @Param("status") OutboxStatus status, @Param("attempts") int attempts, @Param("error") String error);

    @Modifying
    @Query("update OutboxEvent e set e.lastError = :error where e.id = :id")
    int noteError(@Param("id") long id, @Param("error") String error);

    /** Operator action: put dead-lettered events back in the queue. */
    @Modifying
    @Query("update OutboxEvent e set e.status = :pending, e.failedAttempts = 0, e.nextAttemptAt = :now, e.lastError = null "
            + "where e.status = :failed")
    int requeueFailed(@Param("pending") OutboxStatus pending, @Param("failed") OutboxStatus failed, @Param("now") Instant now);

    long countByStatus(OutboxStatus status);

    @Query("select min(e.createdAt) from OutboxEvent e where e.status = :status")
    Optional<Instant> oldestCreatedAt(@Param("status") OutboxStatus status);

    List<OutboxEvent> findByEventType(String eventType);
}
