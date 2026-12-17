package com.demo.upimesh;

import com.demo.upimesh.model.*;
import com.demo.upimesh.service.AuditService;
import com.demo.upimesh.service.BridgeIngestionService;
import com.demo.upimesh.service.BridgeIngestionService.IngestResult;
import com.demo.upimesh.service.DemoService;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;

import static com.demo.upimesh.TestFixtures.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

/**
 * "How do you prevent double spending?"
 *   code:  SettlementService - row locks in sorted order + atomic conditional UPDATE ... WHERE balance >= :amt
 *   db:    CHECK (balance >= 0)
 *   tests: this class (through the full service stack) + LedgerSchemaIntegrityTest (same protocol in raw SQL)
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:dblspend;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000")
class DoubleSpendConcurrencyTest {

    @Autowired private DemoService demo;
    @Autowired private BridgeIngestionService bridge;
    @Autowired private AccountRepository accounts;
    @Autowired private TransactionRepository txs;
    @SpyBean private AuditService audit;

    private IngestResult send(MeshPacket p) { return bridge.ingest(p, "bridge-1", 1); }

    @Test
    void two_concurrent_800_payments_from_1000_only_one_succeeds() throws Exception {
        for (int round = 0; round < 10; round++) {
            Account alice = newAccount(demo, "alice", "1000.00");
            Account bob = newAccount(demo, "bob", "0.00");
            Account carol = newAccount(demo, "carol", "0.00");
            MeshPacket toBob = demo.createPacket(alice.getVpa(), bob.getVpa(), new BigDecimal("800.00"), null, 5);
            MeshPacket toCarol = demo.createPacket(alice.getVpa(), carol.getVpa(), new BigDecimal("800.00"), null, 5);

            List<Callable<String>> tasks = List.of(() -> send(toBob).outcome(), () -> send(toCarol).outcome());
            List<String> outcomes = runConcurrently(tasks);

            assertEquals(1, count(outcomes, "SETTLED"), "round " + round);
            assertEquals(1, count(outcomes, "REJECTED"), "round " + round);
            assertEquals(new BigDecimal("200.00"), balanceOf(accounts, alice.getVpa()));
            assertEquals(new BigDecimal("800.00"),
                    balanceOf(accounts, bob.getVpa()).add(balanceOf(accounts, carol.getVpa())));
        }
    }

    @Test
    void twenty_concurrent_100_payments_from_1000_exactly_ten_succeed_and_balance_never_goes_negative() throws Exception {
        Account alice = newAccount(demo, "alice", "1000.00");
        Account bob = newAccount(demo, "bob", "0.00");
        List<Callable<String>> tasks = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            MeshPacket p = demo.createPacket(alice.getVpa(), bob.getVpa(), new BigDecimal("100.00"), null, 5);
            tasks.add(() -> send(p).outcome());
        }
        List<String> outcomes = runConcurrently(tasks);

        assertEquals(10, count(outcomes, "SETTLED"));
        assertEquals(10, count(outcomes, "REJECTED"));
        assertEquals(new BigDecimal("0.00"), balanceOf(accounts, alice.getVpa()));
        assertEquals(new BigDecimal("1000.00"), balanceOf(accounts, bob.getVpa()));
    }

    @Test
    void opposite_direction_transfers_do_not_deadlock_and_money_is_conserved() throws Exception {
        Account a = newAccount(demo, "alice", "5000.00");
        Account b = newAccount(demo, "bob", "5000.00");
        List<Callable<String>> tasks = new ArrayList<>();
        for (int i = 0; i < 15; i++) {
            MeshPacket ab = demo.createPacket(a.getVpa(), b.getVpa(), new BigDecimal("10.00"), null, 5);
            MeshPacket ba = demo.createPacket(b.getVpa(), a.getVpa(), new BigDecimal("10.00"), null, 5);
            tasks.add(() -> send(ab).outcome());
            tasks.add(() -> send(ba).outcome());
        }
        List<String> outcomes = runConcurrently(tasks);

        assertEquals(30, count(outcomes, "SETTLED"), "no RETRY_LATER (deadlock victims) expected");
        assertEquals(new BigDecimal("10000.00"), balanceOf(accounts, a.getVpa()).add(balanceOf(accounts, b.getVpa())));
    }

    @Test
    void insufficient_balance_is_a_recorded_rejection_that_does_not_touch_balances() {
        Account a = newAccount(demo, "alice", "100.00");
        Account b = newAccount(demo, "bob", "0.00");
        MeshPacket p = demo.createPacket(a.getVpa(), b.getVpa(), new BigDecimal("500.00"), null, 5);

        IngestResult r = send(p);

        assertEquals("REJECTED", r.outcome());
        assertEquals("INSUFFICIENT_FUNDS", r.reason());
        assertEquals("REJECTED", txs.findById(r.transactionId()).orElseThrow().getStatus().name());
        assertEquals(new BigDecimal("100.00"), balanceOf(accounts, a.getVpa()));
        assertEquals(new BigDecimal("0.00"), balanceOf(accounts, b.getVpa()));

        // retrying the same packet returns the same recorded answer
        IngestResult retry = send(p);
        assertEquals("DUPLICATE_DROPPED", retry.outcome());
        assertEquals("REJECTED", retry.status());
    }

    @Test
    void a_failure_after_debit_and_credit_rolls_everything_back_and_the_retry_succeeds() {
        Account a = newAccount(demo, "alice", "1000.00");
        Account b = newAccount(demo, "bob", "0.00");
        MeshPacket p = demo.createPacket(a.getVpa(), b.getVpa(), new BigDecimal("300.00"), null, 5);

        // Simulate the database/process failing at the very last step of the settlement transaction,
        // i.e. AFTER the debit and the credit statements have already executed.
        Mockito.doThrow(new RuntimeException("simulated crash"))
                .when(audit).record(eq(AuditEventType.TRANSACTION_SETTLED), any(), any(), any(), any(), any(), any(), any(), any());

        IngestResult failed = send(p);

        assertEquals("ERROR", failed.outcome());
        assertFalse(failed.toString().contains("simulated crash"), "internal message must not reach the client");
        assertEquals(new BigDecimal("1000.00"), balanceOf(accounts, a.getVpa()), "debit rolled back");
        assertEquals(new BigDecimal("0.00"), balanceOf(accounts, b.getVpa()), "credit rolled back");
        assertTrue(txs.findByPacketHash(failed.packetHash()).isEmpty(), "no half-written transaction row");

        // The failure did NOT 'burn' the packet: once the fault clears, the same request settles.
        Mockito.reset(audit);
        IngestResult retry = send(p);
        assertEquals("SETTLED", retry.outcome());
        assertEquals(new BigDecimal("700.00"), balanceOf(accounts, a.getVpa()));
        assertEquals(new BigDecimal("300.00"), balanceOf(accounts, b.getVpa()));
    }
}
