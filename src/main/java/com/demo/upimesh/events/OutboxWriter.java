package com.demo.upimesh.events;

/**
 * Records an event in the SAME database transaction as the state change it describes.
 * Implementations must refuse to run outside a transaction: an outbox row written on its own connection would
 * reintroduce the dual-write problem the pattern exists to solve.
 */
public interface OutboxWriter {
    void write(PaymentEvent event);
}
