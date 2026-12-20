package com.demo.upimesh.crypto;

/**
 * A key source failed. The message is deliberately generic (no tokens, no secret ids, no response bodies, no key
 * material): it ends up in logs and in startup failures.
 */
public class KeyManagementException extends RuntimeException {
    public KeyManagementException(String message) {
        super(message, null, false, false);
    }
}
