package com.demo.upimesh.core;

import com.demo.upimesh.model.PaymentInstruction;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.security.KeyPair;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** AUTHENTICATION + INTEGRITY: Ed25519 signature over the canonical payment fields. */
class PaymentSignerTest {

    private final KeyPair alice = PaymentSigner.generateKeyPair();

    private PaymentInstruction signed(KeyPair key) {
        PaymentInstruction p = new PaymentInstruction("alice@demo", "bob@demo", new BigDecimal("100.00"),
                null, UUID.randomUUID().toString(), 1_700_000_000_000L);
        p.setSignature(PaymentSigner.sign(p, key.getPrivate()));
        return p;
    }

    @Test
    void valid_signature_verifies() {
        assertTrue(PaymentSigner.verify(signed(alice), alice.getPublic()));
    }

    @Test
    void signature_from_a_different_key_is_rejected() {
        KeyPair mallory = PaymentSigner.generateKeyPair();
        assertFalse(PaymentSigner.verify(signed(mallory), alice.getPublic()), "forged payment from alice");
    }

    @Test
    void any_modified_field_invalidates_the_signature() {
        PaymentInstruction original = signed(alice);

        PaymentInstruction t = copy(original); t.setAmount(new BigDecimal("100000.00"));
        assertFalse(PaymentSigner.verify(t, alice.getPublic()), "amount");
        t = copy(original); t.setReceiverVpa("mallory@demo");
        assertFalse(PaymentSigner.verify(t, alice.getPublic()), "receiver");
        t = copy(original); t.setSenderVpa("carol@demo");
        assertFalse(PaymentSigner.verify(t, alice.getPublic()), "sender");
        t = copy(original); t.setNonce(UUID.randomUUID().toString());
        assertFalse(PaymentSigner.verify(t, alice.getPublic()), "nonce");
        t = copy(original); t.setSignedAt(original.getSignedAt() + 1);
        assertFalse(PaymentSigner.verify(t, alice.getPublic()), "timestamp");
    }

    @Test
    void amount_scale_does_not_change_the_signed_meaning() {
        PaymentInstruction p = signed(alice);
        PaymentInstruction same = copy(p); same.setAmount(new BigDecimal("100"));
        assertTrue(PaymentSigner.verify(same, alice.getPublic()), "100 == 100.00");
    }

    @Test
    void malformed_signature_never_throws_just_fails() {
        PaymentInstruction p = signed(alice);
        for (String bad : new String[]{"", "!!!not-base64!!!", "AAAA", "A".repeat(200)}) {
            p.setSignature(bad);
            assertFalse(PaymentSigner.verify(p, alice.getPublic()), bad);
        }
        p.setSignature(null);
        assertFalse(PaymentSigner.verify(p, alice.getPublic()));
    }

    @Test
    void delimiter_injection_cannot_create_ambiguous_canonical_forms() {
        PaymentInstruction p = signed(alice);
        p.setReceiverVpa("bob@demo\nattacker@demo");
        assertThrows(IllegalArgumentException.class, () -> PaymentSigner.canonical(p));
        assertFalse(PaymentSigner.verify(p, alice.getPublic()));
    }

    @Test
    void fingerprint_identifies_intent_not_timestamp_or_signature() {
        PaymentInstruction a = signed(alice);
        PaymentInstruction retry = copy(a);
        retry.setSignedAt(a.getSignedAt() + 5000);
        retry.setSignature(PaymentSigner.sign(retry, alice.getPrivate()));
        assertEquals(PaymentSigner.fingerprint(a), PaymentSigner.fingerprint(retry), "same intent");

        PaymentInstruction other = copy(a); other.setAmount(new BigDecimal("101.00"));
        assertNotEquals(PaymentSigner.fingerprint(a), PaymentSigner.fingerprint(other), "different content");
    }

    @Test
    void public_key_round_trips_and_garbage_is_rejected() {
        String enc = PaymentSigner.encodePublicKey(alice.getPublic());
        assertEquals(alice.getPublic(), PaymentSigner.decodePublicKey(enc));
        assertThrows(IllegalArgumentException.class, () -> PaymentSigner.decodePublicKey("garbage"));
    }

    static PaymentInstruction copy(PaymentInstruction p) {
        PaymentInstruction c = new PaymentInstruction(p.getSenderVpa(), p.getReceiverVpa(), p.getAmount(),
                p.getPinHash(), p.getNonce(), p.getSignedAt());
        c.setSignature(p.getSignature());
        return c;
    }
}
