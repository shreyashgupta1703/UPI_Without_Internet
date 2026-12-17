package com.demo.upimesh.crypto;

/** Deliberately opaque: the message never describes WHY decryption failed (no oracle for attackers). */
public class CryptoException extends RuntimeException {
    public CryptoException(String message) {
        super(message, null, false, false);
    }
}
