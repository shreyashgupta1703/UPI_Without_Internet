package com.demo.upimesh.model;

public enum AuditEventType {
    TRANSACTION_CREATED,     // authenticated payment accepted for processing
    STATE_TRANSITION,        // every status change, with from/to
    TRANSACTION_SETTLED,
    TRANSACTION_REJECTED,    // business rejection (e.g. insufficient funds)
    DUPLICATE_DETECTED,      // same packet / same payment intent delivered again (safe retry)
    NONCE_REUSE_CONFLICT,    // same nonce, different content => replay / tampering attempt
    DECRYPTION_FAILED,
    MALFORMED_PAYLOAD,
    SIGNATURE_INVALID,
    STALE_PACKET,
    FUTURE_DATED,
    VALIDATION_FAILED,
    RATE_LIMITED,
    SETTLEMENT_RETRYABLE_FAILURE, // transient DB failure; nothing was applied, retry is safe
    INTERNAL_ERROR
}
