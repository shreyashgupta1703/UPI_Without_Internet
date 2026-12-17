package com.demo.upimesh.core;

import com.demo.upimesh.core.PaymentValidator.Violation;
import com.demo.upimesh.model.PaymentInstruction;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class PaymentValidatorTest {

    private PaymentInstruction ok() {
        PaymentInstruction p = new PaymentInstruction("alice@demo", "bob@demo", new BigDecimal("10.50"),
                null, UUID.randomUUID().toString(), 1L);
        p.setSignature("c2ln");
        return p;
    }

    @Test void valid_passes_both_stages() {
        assertTrue(PaymentValidator.checkFormat(ok()).isEmpty());
        assertTrue(PaymentValidator.checkSemantics(ok(), PaymentValidator.DEFAULT_MAX_AMOUNT).isEmpty());
    }
    @Test void missing_fields() {
        PaymentInstruction p = ok(); p.setNonce(null);
        assertEquals(Violation.MISSING_FIELD, PaymentValidator.checkFormat(p).orElseThrow());
        assertEquals(Violation.MISSING_FIELD, PaymentValidator.checkFormat(null).orElseThrow());
    }
    @Test void bad_vpa_including_newline_injection() {
        for (String bad : new String[]{"nope", "a@b", "alice@demo\nx@y", "al ice@demo", "alice@@demo", ""}) {
            PaymentInstruction p = ok(); p.setSenderVpa(bad);
            assertEquals(Violation.BAD_VPA, PaymentValidator.checkFormat(p).orElseThrow(), bad);
        }
    }
    @Test void bad_nonce() {
        PaymentInstruction p = ok(); p.setNonce("not-a-uuid");
        assertEquals(Violation.BAD_NONCE, PaymentValidator.checkFormat(p).orElseThrow());
    }
    @Test void amount_scale_is_limited_to_two_places() {
        PaymentInstruction p = ok(); p.setAmount(new BigDecimal("1.001"));
        assertEquals(Violation.BAD_AMOUNT_SCALE, PaymentValidator.checkFormat(p).orElseThrow());
        p.setAmount(new BigDecimal("1.100")); // trailing zeros are fine
        assertTrue(PaymentValidator.checkFormat(p).isEmpty());
    }
    @Test void semantics_amount_and_self_transfer() {
        PaymentInstruction p = ok(); p.setAmount(BigDecimal.ZERO);
        assertEquals(Violation.AMOUNT_NOT_POSITIVE, PaymentValidator.checkSemantics(p, PaymentValidator.DEFAULT_MAX_AMOUNT).orElseThrow());
        p.setAmount(new BigDecimal("-1"));
        assertEquals(Violation.AMOUNT_NOT_POSITIVE, PaymentValidator.checkSemantics(p, PaymentValidator.DEFAULT_MAX_AMOUNT).orElseThrow());
        p.setAmount(new BigDecimal("100000.01"));
        assertEquals(Violation.AMOUNT_TOO_LARGE, PaymentValidator.checkSemantics(p, PaymentValidator.DEFAULT_MAX_AMOUNT).orElseThrow());
        p = ok(); p.setReceiverVpa("ALICE@demo");
        assertEquals(Violation.SELF_TRANSFER, PaymentValidator.checkSemantics(p, PaymentValidator.DEFAULT_MAX_AMOUNT).orElseThrow());
    }
}
