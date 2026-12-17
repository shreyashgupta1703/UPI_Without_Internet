package com.demo.upimesh.service;

/** The payment cannot be processed (e.g. unknown receiver). Thrown BEFORE any write happens. */
public class PaymentRejectedException extends RuntimeException {
    private final String code;

    public PaymentRejectedException(String code) {
        super(code, null, false, false);
        this.code = code;
    }

    public String code() { return code; }
}
