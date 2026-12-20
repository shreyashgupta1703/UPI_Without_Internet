package com.demo.upimesh.events;

/**
 * Delivers one event to the broker and returns only when the broker has ACKNOWLEDGED it (or throws).
 *
 * @throws TransientPublishException  the broker is unavailable/slow: keep the event, retry later
 * @throws PermanentPublishException  this event can never be published (e.g. too large): count the attempt
 */
public interface EventSender {
    void send(OutboxMessage message);
}
