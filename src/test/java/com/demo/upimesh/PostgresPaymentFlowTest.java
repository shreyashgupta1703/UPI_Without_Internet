package com.demo.upimesh;

import com.demo.upimesh.model.*;
import com.demo.upimesh.service.BridgeIngestionService;
import com.demo.upimesh.service.BridgeIngestionService.IngestResult;
import com.demo.upimesh.service.DemoService;
import com.demo.upimesh.support.PostgresTestSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;

import static com.demo.upimesh.TestFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The whole application (Flyway migrations, JPA mapping, locking, idempotency, optimistic locking) on a
 * REAL PostgreSQL. Skipped when no PostgreSQL is available (see PostgresTestSupport).
 */
@SpringBootTest
@ActiveProfiles("test")
@EnabledIf("com.demo.upimesh.support.PostgresTestSupport#isAvailable")
class PostgresPaymentFlowTest {

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        PostgresTestSupport.Target t = PostgresTestSupport.target();
        String schema = "it_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection c = DriverManager.getConnection(t.jdbcUrl(), t.user(), t.password());
             Statement s = c.createStatement()) {
            s.execute("CREATE SCHEMA " + schema);
        }
        String sep = t.jdbcUrl().contains("?") ? "&" : "?";
        registry.add("spring.datasource.url", () -> t.jdbcUrl() + sep + "currentSchema=" + schema);
        registry.add("spring.datasource.username", t::user);
        registry.add("spring.datasource.password", t::password);
    }

    @Autowired private DemoService demo;
    @Autowired private BridgeIngestionService bridge;
    @Autowired private AccountRepository accounts;
    @Autowired private TransactionRepository txs;
    @Autowired private JdbcTemplate jdbc;

    private IngestResult send(MeshPacket p) { return bridge.ingest(p, "bridge-pg", 1); }

    @Test
    void flyway_migrations_were_applied_to_postgresql() {
        Integer applied = jdbc.queryForObject("select count(*) from flyway_schema_history where success", Integer.class);
        assertTrue(applied != null && applied >= 2, "V1 and V2 (and later) must be applied");
        for (String table : List.of("accounts", "transactions", "audit_events")) {
            Integer n = jdbc.queryForObject("select count(*) from information_schema.tables "
                    + "where table_schema = current_schema() and table_name = ?", Integer.class, table);
            assertEquals(1, n, table);
        }
    }

    @Test
    void the_database_itself_refuses_a_negative_balance() {
        Account a = newAccount(demo, "alice", "10.00");
        assertThrows(DataIntegrityViolationException.class,
                () -> jdbc.update("update accounts set balance = -1 where vpa = ?", a.getVpa()));
    }

    @Test
    void duplicate_idempotency_keys_are_refused_by_the_database() {
        Account a = newAccount(demo, "alice", "100.00"), b = newAccount(demo, "bob", "0.00");
        send(demo.createPacket(a.getVpa(), b.getVpa(), new BigDecimal("10.00"), null, 5));
        Transaction existing = txs.findAll().stream().filter(t -> t.getSenderVpa().equals(a.getVpa())).findFirst().orElseThrow();
        Transaction clone = Transaction.authenticated(existing.getPacketHash(), a.getVpa(), b.getVpa(),
                new BigDecimal("10.00"), Instant.now(), "n", 0, UUID.randomUUID().toString(), "fp", null, null);
        assertThrows(DataIntegrityViolationException.class, () -> txs.saveAndFlush(clone));
    }

    @Test
    void settlement_is_atomic_and_idempotent_on_postgresql() throws Exception {
        Account a = newAccount(demo, "alice", "1000.00"), b = newAccount(demo, "bob", "0.00");
        MeshPacket p = demo.createPacket(a.getVpa(), b.getVpa(), new BigDecimal("100.00"), null, 5);
        List<Callable<String>> tasks = new ArrayList<>();
        for (int i = 0; i < 8; i++) tasks.add(() -> send(p).outcome());
        List<String> outcomes = runConcurrently(tasks);
        assertEquals(1, count(outcomes, "SETTLED"));
        assertEquals(7, count(outcomes, "DUPLICATE_DROPPED"));
        assertEquals(new BigDecimal("900.00"), balanceOf(accounts, a.getVpa()));
    }

    @Test
    void two_concurrent_800_payments_from_1000_only_one_succeeds_on_postgresql() throws Exception {
        for (int round = 0; round < 5; round++) {
            Account alice = newAccount(demo, "alice", "1000.00");
            Account bob = newAccount(demo, "bob", "0.00"), carol = newAccount(demo, "carol", "0.00");
            MeshPacket toBob = demo.createPacket(alice.getVpa(), bob.getVpa(), new BigDecimal("800.00"), null, 5);
            MeshPacket toCarol = demo.createPacket(alice.getVpa(), carol.getVpa(), new BigDecimal("800.00"), null, 5);
            List<String> outcomes = runConcurrently(List.of(() -> send(toBob).outcome(), () -> send(toCarol).outcome()));
            assertEquals(1, count(outcomes, "SETTLED"), "round " + round);
            assertEquals(1, count(outcomes, "REJECTED"), "round " + round);
            assertEquals(new BigDecimal("200.00"), balanceOf(accounts, alice.getVpa()));
        }
    }

    @Test
    void opposite_direction_transfers_do_not_deadlock_on_postgresql() throws Exception {
        Account a = newAccount(demo, "alice", "5000.00"), b = newAccount(demo, "bob", "5000.00");
        List<Callable<String>> tasks = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            MeshPacket ab = demo.createPacket(a.getVpa(), b.getVpa(), new BigDecimal("10.00"), null, 5);
            MeshPacket ba = demo.createPacket(b.getVpa(), a.getVpa(), new BigDecimal("10.00"), null, 5);
            tasks.add(() -> send(ab).outcome());
            tasks.add(() -> send(ba).outcome());
        }
        assertEquals(20, count(runConcurrently(tasks), "SETTLED"), "no RETRY_LATER (deadlock victims) expected");
        assertEquals(new BigDecimal("10000.00"), balanceOf(accounts, a.getVpa()).add(balanceOf(accounts, b.getVpa())));
    }

    @Test
    void optimistic_locking_detects_a_concurrent_update_of_the_same_account_row() {
        Account fresh = newAccount(demo, "alice", "10.00");
        Account first = accounts.findById(fresh.getVpa()).orElseThrow();
        Account second = accounts.findById(fresh.getVpa()).orElseThrow(); // same version as `first`
        first.setDevicePublicKey(first.getDevicePublicKey());              // touch + save => version bump
        first.setBalance(first.getBalance().add(BigDecimal.ONE));
        accounts.saveAndFlush(first);
        second.setBalance(second.getBalance().add(BigDecimal.TEN));        // stale write
        assertThrows(ObjectOptimisticLockingFailureException.class, () -> accounts.saveAndFlush(second));
        assertEquals(new BigDecimal("11.00"), balanceOf(accounts, fresh.getVpa()), "the stale update was NOT applied");
    }
}
