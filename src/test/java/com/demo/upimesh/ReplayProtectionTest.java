package com.demo.upimesh;

import com.demo.upimesh.core.PaymentSigner;
import com.demo.upimesh.model.*;
import com.demo.upimesh.service.BridgeIngestionService;
import com.demo.upimesh.service.BridgeIngestionService.IngestResult;
import com.demo.upimesh.service.DemoService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.math.BigDecimal;
import java.security.KeyPair;
import java.util.UUID;

import static com.demo.upimesh.TestFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * "How do you prevent replay attacks?"  AUTHENTICATION (signature), INTEGRITY (GCM + signature),
 * REPLAY PROTECTION (timestamp window + nonce uniqueness) and IDEMPOTENCY are separate gates in
 * BridgeIngestionService; this class exercises each of them.
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:replay;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000")
class ReplayProtectionTest {

    @Autowired private DemoService demo;
    @Autowired private BridgeIngestionService bridge;
    @Autowired private AccountRepository accounts;
    @Autowired private AuditEventRepository audit;
    @Autowired private com.demo.upimesh.crypto.ServerKeyHolder serverKey;

    private IngestResult send(MeshPacket p) { return bridge.ingest(p, "bridge-1", 1); }

    private MeshPacket packetAt(Account a, Account b, long signedAt) {
        return demo.wrap(demo.signedInstruction(a.getVpa(), b.getVpa(), new BigDecimal("10.00"),
                UUID.randomUUID().toString(), signedAt), 5);
    }

    // ---------------------------------------------------------------- freshness

    @Test
    void expired_timestamp_is_rejected_and_nothing_moves() {
        Account a = newAccount(demo, "alice", "100.00"), b = newAccount(demo, "bob", "0.00");
        IngestResult r = send(packetAt(a, b, System.currentTimeMillis() - 2 * 86_400_000L));
        assertEquals("INVALID", r.outcome());
        assertEquals("STALE_PACKET", r.reason());
        assertEquals(new BigDecimal("100.00"), balanceOf(accounts, a.getVpa()));
    }

    @Test
    void timestamp_from_the_future_beyond_clock_skew_is_rejected() {
        Account a = newAccount(demo, "alice", "100.00"), b = newAccount(demo, "bob", "0.00");
        IngestResult r = send(packetAt(a, b, System.currentTimeMillis() + 3_600_000L));
        assertEquals("FUTURE_DATED", r.reason());
    }

    @Test
    void small_clock_skew_is_tolerated() {
        Account a = newAccount(demo, "alice", "100.00"), b = newAccount(demo, "bob", "0.00");
        assertEquals("SETTLED", send(packetAt(a, b, System.currentTimeMillis() + 60_000L)).outcome());
    }

    // -------------------------------------------------------------------- nonce

    @Test
    void reused_nonce_with_the_same_content_does_not_pay_twice() {
        Account a = newAccount(demo, "alice", "100.00"), b = newAccount(demo, "bob", "0.00");
        PaymentInstruction i = demo.signedInstruction(a.getVpa(), b.getVpa(), new BigDecimal("10.00"),
                UUID.randomUUID().toString(), System.currentTimeMillis());
        assertEquals("SETTLED", send(demo.wrap(i, 5)).outcome());
        assertEquals("DUPLICATE_DROPPED", send(demo.wrap(i, 5)).outcome());
        assertEquals(new BigDecimal("90.00"), balanceOf(accounts, a.getVpa()));
    }

    @Test
    void reused_nonce_with_different_content_is_flagged_as_a_replay_attempt_in_the_audit_trail() {
        Account a = newAccount(demo, "alice", "100.00"), b = newAccount(demo, "bob", "0.00");
        String nonce = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();
        IngestResult first = send(demo.wrap(demo.signedInstruction(a.getVpa(), b.getVpa(), new BigDecimal("10.00"), nonce, now), 5));
        IngestResult second = send(demo.wrap(demo.signedInstruction(a.getVpa(), b.getVpa(), new BigDecimal("50.00"), nonce, now), 5));

        assertEquals("CONFLICT", second.outcome());
        assertTrue(audit.findByTransactionIdOrderByIdAsc(first.transactionId()).stream()
                .anyMatch(e -> e.getEventType() == AuditEventType.NONCE_REUSE_CONFLICT));
        assertEquals(new BigDecimal("90.00"), balanceOf(accounts, a.getVpa()));
    }

    @Test
    void rewriting_the_outer_packet_id_does_not_create_a_second_payment() {
        Account a = newAccount(demo, "alice", "100.00"), b = newAccount(demo, "bob", "0.00");
        MeshPacket p = packetAt(a, b, System.currentTimeMillis());
        assertEquals("SETTLED", send(p).outcome());
        p.setPacketId(UUID.randomUUID().toString()); // a malicious intermediate relabels the packet
        assertEquals("DUPLICATE_DROPPED", send(p).outcome());
        assertEquals(new BigDecimal("90.00"), balanceOf(accounts, a.getVpa()));
    }

    // ---------------------------------------------- authentication + integrity

    @Test
    void a_forger_who_only_has_the_public_server_key_cannot_spend_alices_money() {
        Account alice = newAccount(demo, "alice", "100.00"), mallory = newAccount(demo, "mallory", "0.00");
        KeyPair attackerKey = PaymentSigner.generateKeyPair(); // not alice's device key
        PaymentInstruction forged = new PaymentInstruction(alice.getVpa(), mallory.getVpa(),
                new BigDecimal("100.00"), null, UUID.randomUUID().toString(), System.currentTimeMillis());
        forged.setSignature(PaymentSigner.sign(forged, attackerKey.getPrivate()));

        IngestResult r = send(demo.wrap(forged, 5)); // perfectly encrypted with the public server key

        assertEquals("INVALID", r.outcome());
        assertEquals("INVALID_SIGNATURE", r.reason());
        assertEquals(new BigDecimal("100.00"), balanceOf(accounts, alice.getVpa()));
        assertEquals(new BigDecimal("0.00"), balanceOf(accounts, mallory.getVpa()));
    }

    @Test
    void a_payload_modified_after_signing_is_rejected() {
        Account a = newAccount(demo, "alice", "1000.00"), b = newAccount(demo, "bob", "0.00");
        PaymentInstruction i = demo.signedInstruction(a.getVpa(), b.getVpa(), new BigDecimal("10.00"),
                UUID.randomUUID().toString(), System.currentTimeMillis());
        i.setAmount(new BigDecimal("999.00")); // attacker raises the amount but cannot re-sign
        IngestResult r = send(demo.wrap(i, 5));
        assertEquals("INVALID_SIGNATURE", r.reason());
        assertEquals(new BigDecimal("1000.00"), balanceOf(accounts, a.getVpa()));
    }

    @Test
    void unknown_sender_is_indistinguishable_from_a_bad_signature() {
        Account b = newAccount(demo, "bob", "0.00");
        KeyPair k = PaymentSigner.generateKeyPair();
        PaymentInstruction i = new PaymentInstruction("ghost@demo", b.getVpa(), new BigDecimal("10.00"),
                null, UUID.randomUUID().toString(), System.currentTimeMillis());
        i.setSignature(PaymentSigner.sign(i, k.getPrivate()));
        assertEquals("INVALID_SIGNATURE", send(demo.wrap(i, 5)).reason());
    }

    @Test
    void tampered_ciphertext_is_rejected_by_authenticated_encryption() {
        Account a = newAccount(demo, "alice", "100.00"), b = newAccount(demo, "bob", "0.00");
        MeshPacket p = packetAt(a, b, System.currentTimeMillis());
        byte[] raw = java.util.Base64.getDecoder().decode(p.getCiphertext());
        raw[raw.length - 1] ^= 1; // flip a bit in the GCM tag
        p.setCiphertext(java.util.Base64.getEncoder().encodeToString(raw));
        assertEquals("INVALID_PACKET", send(p).reason());
    }

    @Test
    void swapping_the_key_id_label_breaks_authentication() {
        Account a = newAccount(demo, "alice", "100.00"), b = newAccount(demo, "bob", "0.00");
        MeshPacket p = packetAt(a, b, System.currentTimeMillis());
        p.setKeyId("not-" + serverKey.getKeyId());
        assertEquals("INVALID_PACKET", send(p).reason());
    }

    @Test
    void invalid_attempts_are_audited_without_sensitive_data() {
        Account a = newAccount(demo, "alice", "100.00"), b = newAccount(demo, "bob", "0.00");
        PaymentInstruction forged = new PaymentInstruction(a.getVpa(), b.getVpa(), new BigDecimal("10.00"),
                null, UUID.randomUUID().toString(), System.currentTimeMillis());
        forged.setSignature(PaymentSigner.sign(forged, PaymentSigner.generateKeyPair().getPrivate()));
        MeshPacket p = demo.wrap(forged, 5);
        IngestResult r = send(p);

        var events = audit.findByPacketHashOrderByIdAsc(r.packetHash());
        assertTrue(events.stream().anyMatch(e -> e.getEventType() == AuditEventType.SIGNATURE_INVALID));
        for (AuditEvent e : events) {
            String dump = String.valueOf(e.getMetadata()) + e.getReasonCode() + e.getBridgeNodeId();
            assertFalse(dump.contains(p.getCiphertext()), "ciphertext must not be audited");
            assertFalse(dump.contains(a.getVpa()), "account identifiers are not needed in pre-auth events");
        }
    }
}
