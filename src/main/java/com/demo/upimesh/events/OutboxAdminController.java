package com.demo.upimesh.events;

import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/** Operator view of the outbox and the recovery action for dead-lettered events. Admin token required. */
@RestController
@RequestMapping("/api/admin/outbox")
public class OutboxAdminController {

    private final OutboxEventRepository repo;
    private final Clock clock;

    public OutboxAdminController(OutboxEventRepository repo, Clock clock) {
        this.repo = repo;
        this.clock = clock;
    }

    @GetMapping
    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("pending", repo.countByStatus(OutboxStatus.PENDING));
        out.put("published", repo.countByStatus(OutboxStatus.PUBLISHED));
        out.put("failed", repo.countByStatus(OutboxStatus.FAILED));
        out.put("oldestPendingAgeSeconds", repo.oldestCreatedAt(OutboxStatus.PENDING)
                .map(t -> Duration.between(t, clock.instant()).toSeconds()).orElse(0L));
        return out;
    }

    @PostMapping("/requeue-failed")
    @Transactional
    public Map<String, Object> requeueFailed() {
        int n = repo.requeueFailed(OutboxStatus.PENDING, OutboxStatus.FAILED, clock.instant());
        return Map.of("requeued", n);
    }
}
