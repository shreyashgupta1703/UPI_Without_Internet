package com.demo.upimesh.db;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the DATABASE-level guarantees against a real H2 engine, using the real Flyway
 * migration files (V1 + V2) and the same SQL statement protocol as SettlementService:
 *
 *   BEGIN
 *   SELECT ... FOR UPDATE  (accounts, sorted vpa) <- row locks, canonical order => no deadlock
 *   INSERT transactions ...                       <- arbiter: UNIQUE(packet_hash), UNIQUE(sender,nonce)
 *   UPDATE accounts SET balance = balance - ? WHERE vpa = ? AND balance >= ?   <- atomic conditional debit
 *   UPDATE accounts SET balance = balance + ? ...  <- credit
 *   UPDATE transactions SET status = ...
 *   COMMIT
 *
 * No Spring involved, so these tests are runnable without Maven dependencies other than H2/JUnit.
 */
abstract class AbstractLedgerContract {

    enum Result { SETTLED, REJECTED, DUPLICATE }

    /** Engine-specific SQLSTATEs. Unique violations are 23505 on every engine. */
    protected abstract String fkViolationState();
    protected abstract String checkViolationState();
    /**
     * PostgreSQL applies LIMIT after skipping locked rows, so a second relay still gets a full batch.
     * H2 applies LIMIT first when it scans an index, so under contention a second relay may get FEWER rows
     * (even none) and simply picks them up on its next poll. Never blocking and never overlapping hold on both.
     */
    protected boolean skipLockedFillsTheBatchExactly() { return true; }

    /** A connection to a database/schema that is empty and private to this test. */
    protected abstract Connection newConnection() throws Exception;
    /** Same isolated database as newConnection() (called from worker threads). */
    protected abstract void prepareIsolatedDatabase() throws Exception;
    protected abstract void dropIsolatedDatabase() throws Exception;

    private Connection admin;

    @BeforeEach
    void setUp() throws Exception {
        prepareIsolatedDatabase();
        admin = newConnection();
        runMigration(admin, "V1__baseline_schema.sql");
        runMigration(admin, "V2__integrity_idempotency_audit.sql");
        runMigration(admin, "V3__outbox_and_consumer_idempotency.sql");
    }

    @AfterEach
    void tearDown() throws Exception {
        admin.close();
        dropIsolatedDatabase();
    }

    // ------------------------------------------------------------------ migration safety

    @Test
    void v2_backfills_legacy_rows_and_keeps_data() throws Exception {
        dropIsolatedDatabase();            // start over: this test needs a database that only has V1
        prepareIsolatedDatabase();
        try (Connection c = newConnection()) {
            runMigration(c, "V1__baseline_schema.sql");
            exec(c, "INSERT INTO accounts(vpa, holder_name, balance, version) VALUES ('a@x','A',100.00,NULL)");
            exec(c, "INSERT INTO accounts(vpa, holder_name, balance, version) VALUES ('b@x','B',50.00,3)");
            exec(c, "INSERT INTO transactions(packet_hash, sender_vpa, receiver_vpa, amount, signed_at, settled_at, bridge_node_id, hop_count, status) "
                    + "VALUES ('h1','a@x','b@x',10.00,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'n1',2,'SETTLED')");
            exec(c, "INSERT INTO transactions(packet_hash, sender_vpa, receiver_vpa, amount, signed_at, settled_at, bridge_node_id, hop_count, status) "
                    + "VALUES ('h2','a@x','b@x',5.00,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'n1',1,'REJECTED')");

            runMigration(c, "V2__integrity_idempotency_audit.sql");
            runMigration(c, "V3__outbox_and_consumer_idempotency.sql");   // the whole chain applies to populated data

            try (ResultSet rs = c.createStatement().executeQuery(
                    "SELECT nonce, payment_fingerprint, version FROM transactions ORDER BY id")) {
                assertTrue(rs.next());
                assertTrue(rs.getString(1).startsWith("legacy-"));
                assertEquals("h1", rs.getString(2));
                assertEquals(0, rs.getLong(3));
                assertTrue(rs.next());
                assertNotEquals(rs.getString(1), "legacy-1", "nonces must be distinct");
            }
            assertEquals(0L, scalar(c, "SELECT version FROM accounts WHERE vpa='a@x'"));
            assertEquals(3L, scalar(c, "SELECT version FROM accounts WHERE vpa='b@x'"));
            assertEquals(2L, scalar(c, "SELECT COUNT(*) FROM transactions"));
        }
    }

    // ------------------------------------------------------------------ constraints

    @Test
    void packet_hash_is_unique() throws Exception {
        seed("alice@demo", "1000.00");
        seed("bob@demo", "0.00");
        insertTx("h1", "alice@demo", "bob@demo", "10.00", UUID.randomUUID().toString(), "SETTLED");
        assertUniqueViolation(() -> insertTx("h1", "alice@demo", "bob@demo", "10.00", UUID.randomUUID().toString(), "SETTLED"));
    }

    @Test
    void sender_nonce_pair_is_unique_even_with_different_ciphertext() throws Exception {
        seed("alice@demo", "1000.00");
        seed("bob@demo", "0.00");
        String nonce = UUID.randomUUID().toString();
        insertTx("hashA", "alice@demo", "bob@demo", "10.00", nonce, "SETTLED");
        assertUniqueViolation(() -> insertTx("hashB", "alice@demo", "bob@demo", "10.00", nonce, "SETTLED"));
        // but the same nonce from a DIFFERENT sender is a different payment intent
        insertTx("hashC", "bob@demo", "alice@demo", "1.00", nonce, "SETTLED");
    }

    @Test
    void foreign_keys_are_enforced() throws Exception {
        seed("alice@demo", "1000.00");
        SQLException e = assertThrows(SQLException.class,
                () -> insertTx("h1", "alice@demo", "ghost@demo", "10.00", UUID.randomUUID().toString(), "SETTLED"));
        assertEquals(fkViolationState(), e.getSQLState(), "referential integrity violation expected");
        e = assertThrows(SQLException.class, () -> exec(admin,
                "INSERT INTO audit_events(event_type, transaction_id, created_at) VALUES ('X', 99999, CURRENT_TIMESTAMP)"));
        assertEquals(fkViolationState(), e.getSQLState());
    }

    @Test
    void check_constraints_protect_financial_invariants() throws Exception {
        seed("alice@demo", "100.00");
        seed("bob@demo", "0.00");
        assertEquals(checkViolationState(), assertThrows(SQLException.class,
                () -> exec(admin, "UPDATE accounts SET balance = -0.01 WHERE vpa='alice@demo'")).getSQLState(), "negative balance");
        assertEquals(checkViolationState(), assertThrows(SQLException.class,
                () -> insertTx("h1", "alice@demo", "bob@demo", "0.00", UUID.randomUUID().toString(), "SETTLED")).getSQLState(), "zero amount");
        assertEquals(checkViolationState(), assertThrows(SQLException.class,
                () -> insertTx("h2", "alice@demo", "bob@demo", "-5.00", UUID.randomUUID().toString(), "SETTLED")).getSQLState(), "negative amount");
        assertEquals(checkViolationState(), assertThrows(SQLException.class,
                () -> insertTx("h3", "alice@demo", "alice@demo", "5.00", UUID.randomUUID().toString(), "SETTLED")).getSQLState(), "self transfer");
        assertEquals(checkViolationState(), assertThrows(SQLException.class,
                () -> insertTx("h4", "alice@demo", "bob@demo", "5.00", UUID.randomUUID().toString(), "DONE")).getSQLState(), "invalid status");
    }

    // ------------------------------------------------------------------ atomicity / rollback

    @Test
    void failure_mid_transfer_rolls_back_debit_credit_and_transaction_row() throws Exception {
        seed("alice@demo", "1000.00");
        seed("bob@demo", "0.00");
        try (Connection c = newConnection()) {
            c.setAutoCommit(false);
            insertTx(c, "h1", "alice@demo", "bob@demo", "300.00", UUID.randomUUID().toString(), "PROCESSING");
            assertEquals(1, update(c, "UPDATE accounts SET balance = balance - 300.00 WHERE vpa='alice@demo' AND balance >= 300.00"));
            assertEquals(1, update(c, "UPDATE accounts SET balance = balance + 300.00 WHERE vpa='bob@demo'"));
            // simulate the database/process failing before COMMIT
            c.rollback();
        }
        assertEquals(new BigDecimal("1000.00"), balance("alice@demo"));
        assertEquals(new BigDecimal("0.00"), balance("bob@demo"));
        assertEquals(0L, scalar(admin, "SELECT COUNT(*) FROM transactions"));
    }

    @Test
    void balance_check_rejects_overdraft_without_touching_balances() throws Exception {
        seed("alice@demo", "100.00");
        seed("bob@demo", "0.00");
        assertEquals(Result.REJECTED, transfer("alice@demo", "bob@demo", "500.00", "h1", UUID.randomUUID().toString()));
        assertEquals(new BigDecimal("100.00"), balance("alice@demo"));
        assertEquals(new BigDecimal("0.00"), balance("bob@demo"));
        assertEquals("REJECTED", str("SELECT status FROM transactions WHERE packet_hash='h1'"));
    }

    // ------------------------------------------------------------------ concurrency

    @Test
    void two_concurrent_800_payments_from_1000_only_one_succeeds() throws Exception {
        for (int round = 0; round < 25; round++) {            // repeat: races are probabilistic
            exec(admin, "DELETE FROM audit_events");
            exec(admin, "DELETE FROM transactions");
            exec(admin, "DELETE FROM accounts");
            seed("alice@demo", "1000.00");
            seed("bob@demo", "0.00");
            seed("carol@demo", "0.00");

            List<Result> results = runConcurrently(
                    () -> transfer("alice@demo", "bob@demo", "800.00", "hA" + UUID.randomUUID(), UUID.randomUUID().toString()),
                    () -> transfer("alice@demo", "carol@demo", "800.00", "hB" + UUID.randomUUID(), UUID.randomUUID().toString()));

            assertEquals(1, count(results, Result.SETTLED), "round " + round);
            assertEquals(1, count(results, Result.REJECTED), "round " + round);
            assertEquals(new BigDecimal("200.00"), balance("alice@demo"));
            assertEquals(new BigDecimal("800.00"), balance("bob@demo").add(balance("carol@demo")));
        }
    }

    @Test
    void many_concurrent_payments_never_overspend_and_money_is_conserved() throws Exception {
        seed("alice@demo", "1000.00");
        seed("bob@demo", "0.00");
        List<Callable<Result>> tasks = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            final int n = i;
            tasks.add(() -> transfer("alice@demo", "bob@demo", "100.00", "h" + n, UUID.randomUUID().toString()));
        }
        List<Result> results = runConcurrently(tasks);

        assertEquals(10, count(results, Result.SETTLED), "exactly 1000/100 payments can succeed");
        assertEquals(30, count(results, Result.REJECTED));
        assertEquals(new BigDecimal("0.00"), balance("alice@demo"));
        assertEquals(new BigDecimal("1000.00"), balance("bob@demo"));
        assertTrue(balance("alice@demo").signum() >= 0);
    }

    @Test
    void opposite_direction_transfers_do_not_deadlock_and_conserve_money() throws Exception {
        seed("alice@demo", "10000.00");
        seed("bob@demo", "10000.00");
        List<Callable<Result>> tasks = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            final int n = i;
            tasks.add(() -> transfer("alice@demo", "bob@demo", "10.00", "ab" + n, UUID.randomUUID().toString()));
            tasks.add(() -> transfer("bob@demo", "alice@demo", "10.00", "ba" + n, UUID.randomUUID().toString()));
        }
        List<Result> results = runConcurrently(tasks);
        assertEquals(60, count(results, Result.SETTLED));
        assertEquals(new BigDecimal("20000.00"), balance("alice@demo").add(balance("bob@demo")));
        assertEquals(new BigDecimal("10000.00"), balance("alice@demo"), "30 out, 30 in");
    }

    @Test
    void same_packet_hash_submitted_concurrently_creates_exactly_one_transaction() throws Exception {
        seed("alice@demo", "1000.00");
        seed("bob@demo", "0.00");
        String hash = "same-ciphertext-hash";
        String nonce = UUID.randomUUID().toString();
        List<Callable<Result>> tasks = new ArrayList<>();
        for (int i = 0; i < 10; i++) tasks.add(() -> transfer("alice@demo", "bob@demo", "100.00", hash, nonce));
        List<Result> results = runConcurrently(tasks);

        assertEquals(1, count(results, Result.SETTLED));
        assertEquals(9, count(results, Result.DUPLICATE));
        assertEquals(1L, scalar(admin, "SELECT COUNT(*) FROM transactions"));
        assertEquals(new BigDecimal("900.00"), balance("alice@demo"), "debited exactly once");
        assertEquals(new BigDecimal("100.00"), balance("bob@demo"), "credited exactly once");
    }

    @Test
    void same_nonce_with_fresh_ciphertext_concurrently_still_creates_one_transaction() throws Exception {
        seed("alice@demo", "1000.00");
        seed("bob@demo", "0.00");
        String nonce = UUID.randomUUID().toString();
        List<Callable<Result>> tasks = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            final int n = i; // every retry re-encrypts => different packet hash, same signed nonce
            tasks.add(() -> transfer("alice@demo", "bob@demo", "100.00", "ciphertext-" + n, nonce));
        }
        List<Result> results = runConcurrently(tasks);

        assertEquals(1, count(results, Result.SETTLED));
        assertEquals(9, count(results, Result.DUPLICATE));
        assertEquals(new BigDecimal("900.00"), balance("alice@demo"));
    }

    @Test
    void different_idempotency_keys_each_create_their_own_transaction() throws Exception {
        seed("alice@demo", "1000.00");
        seed("bob@demo", "0.00");
        List<Callable<Result>> tasks = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            final int n = i;
            tasks.add(() -> transfer("alice@demo", "bob@demo", "100.00", "diff-" + n, UUID.randomUUID().toString()));
        }
        List<Result> results = runConcurrently(tasks);
        assertEquals(5, count(results, Result.SETTLED));
        assertEquals(new BigDecimal("500.00"), balance("alice@demo"));
    }

    // ------------------------------------------------------------------ transactional outbox

    private static java.sql.Timestamp ts(long epochMillis) { return new java.sql.Timestamp(epochMillis); }

    private long insertOutbox(Connection c, String eventId, String status, long nextAttemptAtMillis) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO outbox_events(event_id, aggregate_type, aggregate_id, event_type, payload, status, "
                        + "failed_attempts, next_attempt_at, created_at) VALUES (?,?,?,?,?,?,0,?,?)",
                Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, eventId); ps.setString(2, "PAYMENT"); ps.setString(3, "1");
            ps.setString(4, "PaymentSettled"); ps.setString(5, "{}"); ps.setString(6, status);
            ps.setTimestamp(7, ts(nextAttemptAtMillis)); ps.setTimestamp(8, ts(System.currentTimeMillis()));
            ps.executeUpdate();
            try (ResultSet k = ps.getGeneratedKeys()) { k.next(); return k.getLong(1); }
        }
    }

    /** The exact claim statement used by JpaOutboxStore / OutboxEventRepository.claim(). */
    private List<Long> claim(Connection c, long nowMillis, int limit) throws SQLException {
        List<Long> ids = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT id FROM outbox_events WHERE status = 'PENDING' "
                + "AND next_attempt_at <= ? ORDER BY id LIMIT " + limit + " FOR UPDATE SKIP LOCKED")) {
            ps.setTimestamp(1, ts(nowMillis));
            try (ResultSet rs = ps.executeQuery()) { while (rs.next()) ids.add(rs.getLong(1)); }
        }
        return ids;
    }

    @Test
    void outbox_claim_returns_due_pending_rows_in_id_order_only() throws Exception {
        long now = System.currentTimeMillis();
        long a = insertOutbox(admin, "e-0000000000000000000000000000000001", "PENDING", now - 1000);
        long future = insertOutbox(admin, "e-0000000000000000000000000000000002", "PENDING", now + 3_600_000);
        long b = insertOutbox(admin, "e-0000000000000000000000000000000003", "PENDING", now - 500);
        insertOutbox(admin, "e-0000000000000000000000000000000004", "PUBLISHED", now - 500);
        insertOutbox(admin, "e-0000000000000000000000000000000005", "FAILED", now - 500);
        assertEquals(List.of(a, b), claim(admin, now, 10), "published, failed and not-yet-due rows are not claimed");
        assertEquals(List.of(a), claim(admin, now, 1), "limit respected");
        assertNotEquals(-1L, future);
    }

    @Test
    void two_relays_polling_at_once_claim_disjoint_batches_and_a_rollback_releases_the_rows() throws Exception {
        long now = System.currentTimeMillis();
        for (int i = 1; i <= 4; i++) insertOutbox(admin, String.format("e-%034d", i), "PENDING", now - 1000);
        try (Connection relayA = newConnection(); Connection relayB = newConnection()) {
            relayA.setAutoCommit(false);
            relayB.setAutoCommit(false);
            List<Long> a = claim(relayA, now, 2);
            List<Long> b = claim(relayB, now, 2);          // must not block and must not see A's rows
            assertEquals(2, a.size(), "relay A claimed " + a);
            if (skipLockedFillsTheBatchExactly()) {
                assertEquals(2, b.size(), "relay B claimed " + b + " (A holds " + a + ")");
            }
            assertTrue(java.util.Collections.disjoint(a, b), "no event is published by two relays: " + a + " vs " + b);
            relayA.rollback();                             // relay A crashes before committing
            List<Long> again = claim(relayB, now, 4);
            assertTrue(again.containsAll(a), "rows claimed by a crashed relay become claimable again (outbox recovery)");
            assertTrue(again.containsAll(b), "and B keeps its own rows");
            relayB.rollback();
        }
    }

    @Test
    void outbox_row_and_payment_commit_or_roll_back_together() throws Exception {
        seed("alice@demo", "1000.00");
        seed("bob@demo", "0.00");
        // success: payment + outbox event in ONE transaction
        try (Connection c = newConnection()) {
            c.setAutoCommit(false);
            update(c, "UPDATE accounts SET balance = balance - 100 WHERE vpa = 'alice@demo'");
            update(c, "UPDATE accounts SET balance = balance + 100 WHERE vpa = 'bob@demo'");
            insertOutbox(c, "e-0000000000000000000000000000000001", "PENDING", System.currentTimeMillis());
            c.commit();
        }
        assertEquals(1L, scalar(admin, "SELECT COUNT(*) FROM outbox_events"));
        assertEquals(bd("900.00"), balance("alice@demo"));
        // failure after the outbox insert: BOTH are undone - there is no "paid but no event" and no "event but no payment"
        try (Connection c = newConnection()) {
            c.setAutoCommit(false);
            update(c, "UPDATE accounts SET balance = balance - 100 WHERE vpa = 'alice@demo'");
            insertOutbox(c, "e-0000000000000000000000000000000002", "PENDING", System.currentTimeMillis());
            c.rollback();
        }
        assertEquals(1L, scalar(admin, "SELECT COUNT(*) FROM outbox_events"));
        assertEquals(bd("900.00"), balance("alice@demo"));
    }

    @Test
    void outbox_constraints_event_id_unique_and_status_values() throws Exception {
        insertOutbox(admin, "e-0000000000000000000000000000000001", "PENDING", System.currentTimeMillis());
        assertUniqueViolation(() -> insertOutbox(admin, "e-0000000000000000000000000000000001", "PENDING", System.currentTimeMillis()));
        assertEquals(checkViolationState(), assertThrows(SQLException.class,
                () -> insertOutbox(admin, "e-0000000000000000000000000000000002", "SENT", System.currentTimeMillis())).getSQLState());
    }

    // ------------------------------------------------------------------ idempotent consumer

    private void markProcessed(Connection c, String consumer, String eventId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO processed_events(consumer, event_id, processed_at) VALUES (?,?,?)")) {
            ps.setString(1, consumer); ps.setString(2, eventId); ps.setTimestamp(3, ts(System.currentTimeMillis()));
            ps.executeUpdate();
        }
    }

    private void notify(Connection c, String eventId, String recipient) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO payment_notifications(event_id, recipient_vpa, kind, message, "
                + "created_at) VALUES (?,?,?,?,?)")) {
            ps.setString(1, eventId); ps.setString(2, recipient); ps.setString(3, "MONEY_RECEIVED");
            ps.setString(4, "m"); ps.setTimestamp(5, ts(System.currentTimeMillis()));
            ps.executeUpdate();
        }
    }

    @Test
    void the_same_event_cannot_be_marked_processed_twice_by_one_consumer() throws Exception {
        String id = "e-0000000000000000000000000000000001";
        markProcessed(admin, "notifications", id);
        assertUniqueViolation(() -> markProcessed(admin, "notifications", id));
        markProcessed(admin, "analytics", id);   // a DIFFERENT consumer has its own record
    }

    @Test
    void consumer_side_effect_and_processed_marker_roll_back_together() throws Exception {
        seed("alice@demo", "1.00");
        String id = "e-0000000000000000000000000000000001";
        try (Connection c = newConnection()) {
            c.setAutoCommit(false);
            notify(c, id, "alice@demo");
            markProcessed(c, "notifications", id);
            c.rollback();                          // e.g. the handler failed or the process died before commit
        }
        assertEquals(0L, scalar(admin, "SELECT COUNT(*) FROM payment_notifications"));
        assertEquals(0L, scalar(admin, "SELECT COUNT(*) FROM processed_events"));
        // so a redelivery processes it normally, exactly once
        try (Connection c = newConnection()) {
            c.setAutoCommit(false);
            notify(c, id, "alice@demo");
            markProcessed(c, "notifications", id);
            c.commit();
        }
        assertEquals(1L, scalar(admin, "SELECT COUNT(*) FROM payment_notifications"));
    }

    @Test
    void two_consumers_handling_the_same_event_at_once_one_wins_and_the_loser_rolls_back_its_side_effect() throws Exception {
        seed("alice@demo", "1.00");
        String id = "e-0000000000000000000000000000000001";
        List<Callable<Result>> tasks = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            tasks.add(() -> {
                try (Connection c = newConnection()) {
                    c.setAutoCommit(false);
                    try {
                        notify(c, id, "alice@demo");
                        markProcessed(c, "notifications", id);
                        c.commit();
                        return Result.SETTLED;
                    } catch (SQLException e) {
                        c.rollback();
                        if ("23505".equals(e.getSQLState())) return Result.DUPLICATE;
                        throw e;
                    }
                }
            });
        }
        List<Result> results = runConcurrently(tasks);
        assertEquals(1, count(results, Result.SETTLED));
        assertEquals(5, count(results, Result.DUPLICATE));
        assertEquals(1L, scalar(admin, "SELECT COUNT(*) FROM payment_notifications"), "side effect applied exactly once");
    }

    // =================================================================== protocol under test

    /** Mirrors SettlementService.settle(). One connection == one DB transaction. */
    private Result transfer(String from, String to, String amount, String packetHash, String nonce) throws Exception {
        try (Connection c = newConnection()) {
            c.setAutoCommit(false);
            try {
                // 1. lock both accounts in canonical (sorted) order. This MUST come before the INSERT:
                //    on PostgreSQL, inserting a row that has a foreign key to accounts takes FOR KEY SHARE
                //    locks on those account rows, and two transactions that each hold a key-share lock and
                //    then ask for FOR UPDATE deadlock each other.
                List<String> order = new ArrayList<>(List.of(from, to));
                Collections.sort(order);
                for (String vpa : order) {
                    try (PreparedStatement ps = c.prepareStatement("SELECT vpa FROM accounts WHERE vpa = ? FOR UPDATE")) {
                        ps.setString(1, vpa);
                        try (ResultSet rs = ps.executeQuery()) { assertTrue(rs.next()); }
                    }
                }
                // 2. the arbiter INSERT: UNIQUE(packet_hash) and UNIQUE(sender, nonce) pick the winner
                long txId;
                try {
                    txId = insertTx(c, packetHash, from, to, amount, nonce, "PROCESSING");
                } catch (SQLException e) {
                    c.rollback();
                    if ("23505".equals(e.getSQLState())) return Result.DUPLICATE;
                    throw e;
                }
                int debited;
                try (PreparedStatement ps = c.prepareStatement(
                        "UPDATE accounts SET balance = balance - ?, version = version + 1 WHERE vpa = ? AND balance >= ?")) {
                    ps.setBigDecimal(1, new BigDecimal(amount));
                    ps.setString(2, from);
                    ps.setBigDecimal(3, new BigDecimal(amount));
                    debited = ps.executeUpdate();
                }
                if (debited == 0) {
                    update(c, "UPDATE transactions SET status='REJECTED', failure_reason='INSUFFICIENT_FUNDS' WHERE id=" + txId);
                    c.commit();
                    return Result.REJECTED;
                }
                try (PreparedStatement ps = c.prepareStatement(
                        "UPDATE accounts SET balance = balance + ?, version = version + 1 WHERE vpa = ?")) {
                    ps.setBigDecimal(1, new BigDecimal(amount));
                    ps.setString(2, to);
                    assertEquals(1, ps.executeUpdate());
                }
                update(c, "UPDATE transactions SET status='SETTLED' WHERE id=" + txId);
                c.commit();
                return Result.SETTLED;
            } catch (Exception e) {
                try { c.rollback(); } catch (SQLException ignored) { }
                throw e;
            }
        }
    }

    // =================================================================== helpers

    private List<Result> runConcurrently(Callable<Result>... tasks) throws Exception {
        return runConcurrently(Arrays.asList(tasks));
    }

    private List<Result> runConcurrently(List<Callable<Result>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(2, tasks.size()));
        try {
            CountDownLatch ready = new CountDownLatch(tasks.size());
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Result>> futures = new ArrayList<>();
            for (Callable<Result> t : tasks) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return t.call();
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            go.countDown();
            List<Result> out = new ArrayList<>();
            for (Future<Result> f : futures) out.add(f.get(60, TimeUnit.SECONDS));
            return out;
        } finally {
            pool.shutdownNow();
        }
    }

    private static int count(List<Result> rs, Result r) {
        return (int) rs.stream().filter(x -> x == r).count();
    }

    private void seed(String vpa, String balance) throws SQLException {
        exec(admin, "INSERT INTO accounts(vpa, holder_name, balance, version) VALUES ('" + vpa + "','" + vpa + "'," + balance + ",0)");
    }

    private long insertTx(String hash, String from, String to, String amount, String nonce, String status) throws SQLException {
        return insertTx(admin, hash, from, to, amount, nonce, status);
    }

    private long insertTx(Connection c, String hash, String from, String to, String amount, String nonce, String status) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO transactions(packet_hash, sender_vpa, receiver_vpa, amount, signed_at, settled_at, bridge_node_id, "
                        + "hop_count, status, nonce, payment_fingerprint) "
                        + "VALUES (?,?,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'node',1,?,?,?)",
                Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, hash);
            ps.setString(2, from);
            ps.setString(3, to);
            ps.setBigDecimal(4, new BigDecimal(amount));
            ps.setString(5, status);
            ps.setString(6, nonce);
            ps.setString(7, "fp-" + nonce);
            ps.executeUpdate();
            try (ResultSet k = ps.getGeneratedKeys()) {
                return k.next() ? k.getLong(1) : -1;
            }
        }
    }

    private static BigDecimal bd(String s) { return new BigDecimal(s); }

    private BigDecimal balance(String vpa) throws SQLException {
        try (PreparedStatement ps = admin.prepareStatement("SELECT balance FROM accounts WHERE vpa=?")) {
            ps.setString(1, vpa);
            try (ResultSet rs = ps.executeQuery()) { assertTrue(rs.next()); return rs.getBigDecimal(1); }
        }
    }

    private String str(String sql) throws SQLException {
        try (ResultSet rs = admin.createStatement().executeQuery(sql)) { assertTrue(rs.next()); return rs.getString(1); }
    }

    private static long scalar(Connection c, String sql) throws SQLException {
        try (ResultSet rs = c.createStatement().executeQuery(sql)) { assertTrue(rs.next()); return rs.getLong(1); }
    }

    private static void exec(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) { s.execute(sql); }
    }

    private static int update(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) { return s.executeUpdate(sql); }
    }

    private interface SqlRunnable { void run() throws Exception; }

    private static void assertUniqueViolation(SqlRunnable r) {
        SQLException e = assertThrows(SQLException.class, r::run);
        assertEquals("23505", e.getSQLState(), "unique violation expected");
    }

    private static void runMigration(Connection c, String file) throws Exception {
        try (InputStream in = AbstractLedgerContract.class.getResourceAsStream("/db/migration/" + file)) {
            assertNotNull(in, file + " not found on classpath");
            String sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            StringBuilder cleaned = new StringBuilder();
            for (String line : sql.split("\n")) {
                int comment = line.indexOf("--");          // strip whole-line and trailing comments
                String code = comment >= 0 ? line.substring(0, comment) : line;
                if (!code.isBlank()) cleaned.append(code).append('\n');
            }
            for (String stmt : cleaned.toString().split(";")) {
                if (!stmt.isBlank()) exec(c, stmt.trim());
            }
        }
    }
}
