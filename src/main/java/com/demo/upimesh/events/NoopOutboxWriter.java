package com.demo.upimesh.events;

/** Used when events are disabled (default for local development): nothing is written, nothing accumulates. */
public final class NoopOutboxWriter implements OutboxWriter {
    @Override public void write(PaymentEvent event) { /* events disabled */ }
}
