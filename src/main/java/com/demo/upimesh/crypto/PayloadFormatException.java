package com.demo.upimesh.crypto;

/** The ciphertext authenticated and decrypted fine, but the plaintext is not a valid payment JSON. */
public class PayloadFormatException extends CryptoException {
    public PayloadFormatException() {
        super("Malformed payload");
    }
}
