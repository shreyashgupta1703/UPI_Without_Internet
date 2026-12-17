package com.demo.upimesh.core;

import com.demo.upimesh.model.PaymentInstruction;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Input validation for decrypted payment instructions.
 *
 * Split in two on purpose:
 *  - checkFormat: purely syntactic; MUST pass before we can canonicalise and
 *    verify the signature (this is what stops delimiter-injection tricks).
 *  - checkSemantics: business rules; run only AFTER the signature is verified.
 */
public final class PaymentValidator {

    public enum Violation {
        MISSING_FIELD, BAD_VPA, BAD_NONCE, BAD_AMOUNT_SCALE, BAD_TIMESTAMP, BAD_SIGNATURE_FORMAT,
        AMOUNT_NOT_POSITIVE, AMOUNT_TOO_LARGE, SELF_TRANSFER
    }

    /** UPI P2P per-transaction cap; configurable via the semantic check argument. */
    public static final BigDecimal DEFAULT_MAX_AMOUNT = new BigDecimal("100000.00");

    private static final Pattern VPA =
            Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{1,63}@[A-Za-z0-9][A-Za-z0-9._-]{1,31}$");
    private static final Pattern NONCE =
            Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final int MAX_SIGNATURE_CHARS = 128; // base64(64 bytes) = 88 chars

    private PaymentValidator() {}

    public static Optional<Violation> checkFormat(PaymentInstruction p) {
        if (p == null || p.getSenderVpa() == null || p.getReceiverVpa() == null
                || p.getAmount() == null || p.getNonce() == null
                || p.getSignedAt() == null || p.getSignature() == null) {
            return Optional.of(Violation.MISSING_FIELD);
        }
        if (!VPA.matcher(p.getSenderVpa()).matches() || !VPA.matcher(p.getReceiverVpa()).matches()) {
            return Optional.of(Violation.BAD_VPA);
        }
        if (!NONCE.matcher(p.getNonce()).matches()) {
            return Optional.of(Violation.BAD_NONCE);
        }
        if (p.getAmount().stripTrailingZeros().scale() > 2) {
            return Optional.of(Violation.BAD_AMOUNT_SCALE);
        }
        if (p.getSignedAt() <= 0) {
            return Optional.of(Violation.BAD_TIMESTAMP);
        }
        if (p.getSignature().isBlank() || p.getSignature().length() > MAX_SIGNATURE_CHARS) {
            return Optional.of(Violation.BAD_SIGNATURE_FORMAT);
        }
        return Optional.empty();
    }

    public static Optional<Violation> checkSemantics(PaymentInstruction p, BigDecimal maxAmount) {
        if (p.getAmount().signum() <= 0) return Optional.of(Violation.AMOUNT_NOT_POSITIVE);
        if (p.getAmount().compareTo(maxAmount) > 0) return Optional.of(Violation.AMOUNT_TOO_LARGE);
        if (p.getSenderVpa().equalsIgnoreCase(p.getReceiverVpa())) return Optional.of(Violation.SELF_TRANSFER);
        return Optional.empty();
    }
}
