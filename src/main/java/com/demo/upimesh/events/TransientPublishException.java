package com.demo.upimesh.events;

public class TransientPublishException extends RuntimeException {
    public TransientPublishException(String message) { super(message, null, false, false); }
}
