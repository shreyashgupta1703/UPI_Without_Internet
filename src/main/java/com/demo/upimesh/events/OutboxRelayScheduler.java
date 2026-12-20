package com.demo.upimesh.events;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/** Triggers the relay on a fixed delay. A failing poll is logged and simply retried on the next tick. */
public class OutboxRelayScheduler {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelayScheduler.class);

    private final OutboxRelayService service;

    public OutboxRelayScheduler(OutboxRelayService service) {
        this.service = service;
    }

    @Scheduled(fixedDelayString = "${upi.events.poll-interval-ms:1000}")
    public void tick() {
        try {
            int n = service.pollOnce();
            if (n > 0) log.info("event=outbox_poll published={}", n);
        } catch (RuntimeException e) {
            log.warn("event=outbox_poll_failed errorClass={}", e.getClass().getSimpleName());
        }
    }
}
