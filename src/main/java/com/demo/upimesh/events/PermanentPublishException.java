package com.demo.upimesh.events;

public class PermanentPublishException extends RuntimeException {
    public PermanentPublishException(String message) { super(message, null, false, false); }
}
