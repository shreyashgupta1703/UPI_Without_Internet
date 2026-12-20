package com.demo.upimesh.events;

/** The event can never be processed (malformed, unknown type). Retrying is pointless: send it to the dead-letter topic. */
public class PoisonEventException extends RuntimeException {
    public PoisonEventException(String message) { super(message, null, false, false); }
}
