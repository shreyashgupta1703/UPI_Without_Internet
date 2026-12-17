package com.demo.upimesh;

import com.demo.upimesh.model.*;
import com.demo.upimesh.service.BridgeIngestionService;
import com.demo.upimesh.service.BridgeIngestionService.IngestResult;
import com.demo.upimesh.service.DemoService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;

import static com.demo.upimesh.TestFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * "How do you prevent duplicate payments?"
 *   code:  BridgeIngestionService (fast path) + SettlementService (arbiter INSERT)
 *   db:    UNIQUE(packet_hash) and UNIQUE(sender_vpa, nonce)  (V1/V2 migrations)
 *   tests: this class + LedgerSchemaIntegrityTest (same race at SQL level)
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:idem;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000")
class PaymentIdempotencyTest {

    @Autowired private DemoService demo;
    @Autowired private BridgeIngestionService bridge;
    @Autowired private AccountRepository accounts;
    @Autowired private TransactionRepository txs;

    private IngestResult send(MeshPacket p) { return bridge.ingest(p, "bridge-1", 1); }

    @Test
    void same_request_twice_returns_the_original_result_and_moves_money_once() {
        Account a = newAccount(demo, "alice", "1000.00");
        Account b = newAccount(demo, "bob", "0.00");
        MeshPacket packet = demo.createPacket(a.getVpa(), b.getVpa(), new BigDecimal("100.00"), null, 5);

        IngestResult first = send(packet);
        IngestResult second = send(packet);

        assertEquals("SETTLED", first.outcome());
        assertEquals("DUPLICATE_DROPPED", second.outcome());
        assertEquals(first.transactionId(), second.transactionId(), "the ORIGINAL transaction is returned");
        assertEquals("SETTLED", second.status());
        assertEquals(new BigDecimal("900.00"), balanceOf(accounts, a.getVpa()));
        assertEquals(new BigDecimal("100.00"), balanceOf(accounts, b.getVpa()));
    }

    @Test
    void the_same_request_ten_times_concurrently_creates_one_logical_transaction() throws Exception {
        Account a = newAccount(demo, "alice", "1000.00");
        Account b = newAccount(demo, "bob", "0.00");
        MeshPacket packet = demo.createPacket(a.getVpa(), b.getVpa(), new BigDecimal("100.00"), null, 5);

        List<Callable<String>> tasks = new ArrayList<>();
        for (int i = 0; i < 10; i++) tasks.add(() -> send(packet).outcome());
        List<String> outcomes = runConcurrently(tasks);

        assertEquals(1, count(outcomes, "SETTLED"));
        assertEquals(9, count(outcomes, "DUPLICATE_DROPPED"));
        assertEquals(new BigDecimal("900.00"), balanceOf(accounts, a.getVpa()));
        assertEquals(new BigDecimal("100.00"), balanceOf(accounts, b.getVpa()));
        assertEquals(1, txs.findAll().stream().filter(t -> t.getSenderVpa().equals(a.getVpa())).count());
    }

    @Test
    void different_payments_are_independent() {
        Account a = newAccount(demo, "alice", "1000.00");
        Account b = newAccount(demo, "bob", "0.00");
        for (int i = 0; i < 3; i++) {
            assertEquals("SETTLED", send(demo.createPacket(a.getVpa(), b.getVpa(), new BigDecimal("100.00"), null, 5)).outcome());
        }
        assertEquals(new BigDecimal("700.00"), balanceOf(accounts, a.getVpa()));
    }

    @Test
    void retry_after_a_lost_response_is_safe_and_the_transaction_can_be_looked_up() {
        Account a = newAccount(demo, "alice", "1000.00");
        Account b = newAccount(demo, "bob", "0.00");
        MeshPacket packet = demo.createPacket(a.getVpa(), b.getVpa(), new BigDecimal("250.00"), null, 5);

        IngestResult original = send(packet); // the server processed it, but the client never saw the response
        // ... network failure / timeout ... the client does not know what happened. It can ask:
        assertEquals("SETTLED", txs.findByPacketHash(original.packetHash()).orElseThrow().getStatus().name());
        // ... or simply retry the identical request:
        IngestResult retry = send(packet);

        assertEquals("DUPLICATE_DROPPED", retry.outcome());
        assertEquals(original.transactionId(), retry.transactionId());
        assertEquals(new BigDecimal("750.00"), balanceOf(accounts, a.getVpa()), "not charged twice");
    }

    @Test
    void a_retry_that_is_re_encrypted_with_the_same_nonce_is_still_one_payment() {
        Account a = newAccount(demo, "alice", "1000.00");
        Account b = newAccount(demo, "bob", "0.00");
        PaymentInstruction instruction = demo.signedInstruction(a.getVpa(), b.getVpa(),
                new BigDecimal("100.00"), UUID.randomUUID().toString(), System.currentTimeMillis());

        MeshPacket first = demo.wrap(instruction, 5);
        MeshPacket retry = demo.wrap(instruction, 5); // fresh RSA-OAEP/AES-GCM randomness => different ciphertext
        assertNotEquals(first.getCiphertext(), retry.getCiphertext());

        assertEquals("SETTLED", send(first).outcome());
        IngestResult r = send(retry);
        assertEquals("DUPLICATE_DROPPED", r.outcome());
        assertEquals(new BigDecimal("900.00"), balanceOf(accounts, a.getVpa()));
    }

    @Test
    void re_encrypted_retries_racing_each_other_still_settle_once() throws Exception {
        Account a = newAccount(demo, "alice", "1000.00");
        Account b = newAccount(demo, "bob", "0.00");
        PaymentInstruction instruction = demo.signedInstruction(a.getVpa(), b.getVpa(),
                new BigDecimal("100.00"), UUID.randomUUID().toString(), System.currentTimeMillis());

        List<Callable<String>> tasks = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            MeshPacket own = demo.wrap(instruction, 5); // each "client retry" has its own ciphertext
            tasks.add(() -> send(own).outcome());
        }
        List<String> outcomes = runConcurrently(tasks);

        assertEquals(1, count(outcomes, "SETTLED"));
        assertEquals(9, count(outcomes, "DUPLICATE_DROPPED"));
        assertEquals(new BigDecimal("900.00"), balanceOf(accounts, a.getVpa()));
    }

    @Test
    void same_payment_id_with_different_content_is_a_conflict_not_a_second_payment() {
        Account a = newAccount(demo, "alice", "1000.00");
        Account b = newAccount(demo, "bob", "0.00");
        String nonce = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();

        assertEquals("SETTLED", send(demo.wrap(demo.signedInstruction(
                a.getVpa(), b.getVpa(), new BigDecimal("100.00"), nonce, now), 5)).outcome());
        IngestResult conflict = send(demo.wrap(demo.signedInstruction(
                a.getVpa(), b.getVpa(), new BigDecimal("900.00"), nonce, now), 5));

        assertEquals("CONFLICT", conflict.outcome());
        assertEquals("IDEMPOTENCY_CONFLICT", conflict.reason());
        assertEquals(new BigDecimal("900.00"), balanceOf(accounts, a.getVpa()), "only the first payment applied");
    }

    @Test
    void duplicate_transaction_reference_is_rejected_by_the_database() {
        Account a = newAccount(demo, "alice", "1000.00");
        Account b = newAccount(demo, "bob", "0.00");
        send(demo.createPacket(a.getVpa(), b.getVpa(), new BigDecimal("10.00"), null, 5));
        Transaction existing = txs.findAll().stream()
                .filter(t -> t.getSenderVpa().equals(a.getVpa())).findFirst().orElseThrow();

        Transaction clone = Transaction.authenticated(existing.getPacketHash(), a.getVpa(), b.getVpa(),
                new BigDecimal("10.00"), Instant.now(), "n", 0, UUID.randomUUID().toString(),
                "fp", null, null);
        assertThrows(DataIntegrityViolationException.class, () -> txs.saveAndFlush(clone),
                "UNIQUE(packet_hash) must reject it even if application code is bypassed");

        Transaction sameNonce = Transaction.authenticated("another-hash-" + UUID.randomUUID(), a.getVpa(), b.getVpa(),
                new BigDecimal("10.00"), Instant.now(), "n", 0, existing.getNonce(), "fp", null, null);
        assertThrows(DataIntegrityViolationException.class, () -> txs.saveAndFlush(sameNonce),
                "UNIQUE(sender_vpa, nonce) must reject it");
    }
}
