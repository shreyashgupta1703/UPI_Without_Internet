package com.demo.upimesh.service;

import com.demo.upimesh.core.FreshnessPolicy;
import com.demo.upimesh.core.OpsMetrics;
import com.demo.upimesh.core.PaymentSigner;
import com.demo.upimesh.crypto.HybridCryptoService;
import com.demo.upimesh.crypto.KeyRing;
import com.demo.upimesh.model.*;
import com.demo.upimesh.ratelimit.AbuseProtection;
import com.demo.upimesh.ratelimit.FailureLockout;
import com.demo.upimesh.ratelimit.InMemoryRateLimiter;
import com.demo.upimesh.service.BridgeIngestionService.IngestResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DataIntegrityViolationException;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.security.KeyPair;
import java.time.Clock;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Runs the REAL BridgeIngestionService / SettlementService / IdempotencyService / AuditService against
 * in-memory fake repositories (JDK dynamic proxies), without Spring or a database.
 *
 * Scope, stated honestly: this verifies the pipeline's gate order, outcomes, idempotency resolution and
 * race handling logic. It does NOT verify transaction rollback or real database locking - those are
 * covered by LedgerSchemaIntegrityTest (real H2, raw SQL) and by the @SpringBootTest classes (which
 * need Maven to run). The fake enforces the same UNIQUE constraints and atomic debit semantics.
 */
class PipelineLogicTest {

    /** Records the events SettlementService writes in the same (fake) transaction as the payment. */
    static final class CapturingOutbox implements com.demo.upimesh.events.OutboxWriter {
        final List<com.demo.upimesh.events.PaymentEvent> events = Collections.synchronizedList(new ArrayList<>());
        @Override public void write(com.demo.upimesh.events.PaymentEvent e) { events.add(e); }
    }

    /** The "database". All access is serialised, standing in for row locks / unique indexes. */
    static final class Ledger {
        final Map<String, Account> accounts = new HashMap<>();
        final List<Transaction> txs = new ArrayList<>();
        final List<AuditEvent> audits = new ArrayList<>();
        final AtomicLong ids = new AtomicLong(1);
        volatile RuntimeException failOnInsert;
    }

    private Ledger ledger;
    private HybridCryptoService crypto;
    private KeyRing ring;
    private BridgeIngestionService bridge;
    private CapturingOutbox outbox;
    private final Map<String, KeyPair> devices = new HashMap<>();

    @BeforeEach
    void setUp() {
        ledger = new Ledger();
        ring = KeyRing.load(false, "k1", null, null);
        crypto = new HybridCryptoService(ring);
        bridge = buildBridge(1000);
        account("alice@demo", "1000.00");
        account("bob@demo", "0.00");
        account("carol@demo", "0.00");
    }

    private BridgeIngestionService buildBridge(int perSenderPerMinute) {
        Clock clock = Clock.systemUTC();
        AccountRepository accounts = proxy(AccountRepository.class, accountHandler());
        TransactionRepository txRepo = proxy(TransactionRepository.class, txHandler());
        AuditEventRepository auditRepo = proxy(AuditEventRepository.class, auditHandler());
        AuditService audit = new AuditService(auditRepo);
        outbox = new CapturingOutbox();
        IdempotencyService idem = new IdempotencyService(txRepo);
        SettlementService settlement = new SettlementService(accounts, txRepo, audit, outbox);
        AbuseProtection protection = new AbuseProtection(new InMemoryRateLimiter(clock),
                new FailureLockout(clock, 20, Duration.ofMinutes(5), Duration.ofSeconds(30), Duration.ofMinutes(15)),
                new FailureLockout(clock, 5, Duration.ofMinutes(5), Duration.ofSeconds(30), Duration.ofMinutes(15)),
                1000, 1000, 1000, perSenderPerMinute);
        return new BridgeIngestionService(crypto, accounts, idem, settlement, audit,
                new FreshnessPolicy(86_400, 300), protection, new OpsMetrics(), clock, new BigDecimal("100000.00"));
    }

    // ------------------------------------------------------------------ scenarios

    @Test
    void valid_signed_payment_settles_and_moves_money_once() {
        IngestResult r = ingest(packet("alice@demo", "bob@demo", "100.00", nonce(), now()));
        assertEquals("SETTLED", r.outcome());
        assertEquals("SETTLED", r.status());
        assertEquals(bd("900.00"), balance("alice@demo"));
        assertEquals(bd("100.00"), balance("bob@demo"));
    }

    @Test
    void same_packet_again_is_a_duplicate_of_the_original_transaction() {
        MeshPacket p = packet("alice@demo", "bob@demo", "100.00", nonce(), now());
        IngestResult first = ingest(p), second = ingest(p);
        assertEquals("DUPLICATE_DROPPED", second.outcome());
        assertEquals(first.transactionId(), second.transactionId());
        assertEquals(bd("900.00"), balance("alice@demo"));
        assertEquals(1, ledger.txs.size());
    }

    @Test
    void re_encrypted_retry_with_same_nonce_is_a_duplicate_by_intent() {
        PaymentInstruction i = signed("alice@demo", "bob@demo", "100.00", nonce(), now());
        MeshPacket a = wrap(i), b = wrap(i);
        assertNotEquals(a.getCiphertext(), b.getCiphertext());
        assertEquals("SETTLED", ingest(a).outcome());
        assertEquals("DUPLICATE_DROPPED", ingest(b).outcome());
        assertEquals(bd("900.00"), balance("alice@demo"));
    }

    @Test
    void same_nonce_with_different_amount_is_a_conflict_and_is_audited() {
        String n = nonce();
        long t = now();
        assertEquals("SETTLED", ingest(packet("alice@demo", "bob@demo", "100.00", n, t)).outcome());
        IngestResult c = ingest(packet("alice@demo", "bob@demo", "500.00", n, t));
        assertEquals("CONFLICT", c.outcome());
        assertEquals("IDEMPOTENCY_CONFLICT", c.reason());
        assertEquals(bd("900.00"), balance("alice@demo"));
        assertTrue(auditTypes().contains(AuditEventType.NONCE_REUSE_CONFLICT));
    }

    @Test
    void forged_signature_is_rejected_and_nothing_is_recorded_as_a_payment() {
        PaymentInstruction forged = new PaymentInstruction("alice@demo", "bob@demo", bd("100.00"), null, nonce(), now());
        forged.setSignature(PaymentSigner.sign(forged, PaymentSigner.generateKeyPair().getPrivate()));
        IngestResult r = ingest(wrap(forged));
        assertEquals("INVALID", r.outcome());
        assertEquals("INVALID_SIGNATURE", r.reason());
        assertEquals(bd("1000.00"), balance("alice@demo"));
        assertTrue(ledger.txs.isEmpty());
        assertTrue(auditTypes().contains(AuditEventType.SIGNATURE_INVALID));
    }

    @Test
    void amount_modified_after_signing_is_rejected() {
        PaymentInstruction i = signed("alice@demo", "bob@demo", "10.00", nonce(), now());
        i.setAmount(bd("999.00"));
        assertEquals("INVALID_SIGNATURE", ingest(wrap(i)).reason());
        assertEquals(bd("1000.00"), balance("alice@demo"));
    }

    @Test
    void unknown_sender_and_sender_without_device_key_look_like_a_bad_signature() {
        PaymentInstruction ghost = new PaymentInstruction("ghost@demo", "bob@demo", bd("1.00"), null, nonce(), now());
        ghost.setSignature(PaymentSigner.sign(ghost, PaymentSigner.generateKeyPair().getPrivate()));
        assertEquals("INVALID_SIGNATURE", ingest(wrap(ghost)).reason());

        ledger.accounts.get("carol@demo").setDevicePublicKey(null);
        PaymentInstruction keyless = new PaymentInstruction("carol@demo", "bob@demo", bd("1.00"), null, nonce(), now());
        keyless.setSignature(PaymentSigner.sign(keyless, PaymentSigner.generateKeyPair().getPrivate()));
        assertEquals("INVALID_SIGNATURE", ingest(wrap(keyless)).reason());
    }

    @Test
    void tampered_ciphertext_is_rejected_as_an_invalid_packet() {
        MeshPacket p = packet("alice@demo", "bob@demo", "10.00", nonce(), now());
        byte[] raw = Base64.getDecoder().decode(p.getCiphertext());
        raw[raw.length - 1] ^= 1;
        p.setCiphertext(Base64.getEncoder().encodeToString(raw));
        assertEquals("INVALID_PACKET", ingest(p).reason());
        assertTrue(auditTypes().contains(AuditEventType.DECRYPTION_FAILED));
    }

    @Test
    void stale_and_future_dated_packets_are_rejected_but_small_skew_is_fine() {
        assertEquals("STALE_PACKET", ingest(packet("alice@demo", "bob@demo", "1.00", nonce(), now() - 2 * 86_400_000L)).reason());
        assertEquals("FUTURE_DATED", ingest(packet("alice@demo", "bob@demo", "1.00", nonce(), now() + 3_600_000L)).reason());
        assertEquals("SETTLED", ingest(packet("alice@demo", "bob@demo", "1.00", nonce(), now() + 60_000L)).outcome());
        assertEquals(bd("999.00"), balance("alice@demo"));
    }

    @Test
    void insufficient_funds_is_a_recorded_rejection_and_retry_returns_the_same_answer() {
        MeshPacket p = packet("alice@demo", "bob@demo", "5000.00", nonce(), now());
        IngestResult r = ingest(p);
        assertEquals("REJECTED", r.outcome());
        assertEquals("INSUFFICIENT_FUNDS", r.reason());
        assertEquals(bd("1000.00"), balance("alice@demo"));
        assertEquals(bd("0.00"), balance("bob@demo"));

        IngestResult retry = ingest(p);
        assertEquals("DUPLICATE_DROPPED", retry.outcome());
        assertEquals("REJECTED", retry.status());
    }

    @Test
    void business_rule_violations_are_invalid_payments_and_create_no_transaction() {
        assertEquals("INVALID_PAYMENT", ingest(packet("alice@demo", "alice@demo", "1.00", nonce(), now())).reason(), "self transfer");
        assertEquals("INVALID_PAYMENT", ingest(packet("alice@demo", "bob@demo", "0.00", nonce(), now())).reason(), "zero amount");
        assertEquals("INVALID_PAYMENT", ingest(packet("alice@demo", "bob@demo", "100000.01", nonce(), now())).reason(), "over the cap");
        assertEquals("INVALID_PAYMENT", ingest(packet("alice@demo", "nobody@demo", "1.00", nonce(), now())).reason(), "unknown receiver");
        assertTrue(ledger.txs.isEmpty());
        assertEquals(bd("1000.00"), balance("alice@demo"));
    }

    @Test
    void per_sender_rate_limit_only_applies_to_that_sender() {
        bridge = buildBridge(2);
        assertEquals("SETTLED", ingest(packet("alice@demo", "bob@demo", "1.00", nonce(), now())).outcome());
        assertEquals("SETTLED", ingest(packet("alice@demo", "bob@demo", "1.00", nonce(), now())).outcome());
        IngestResult limited = ingest(packet("alice@demo", "bob@demo", "1.00", nonce(), now()));
        assertEquals("RATE_LIMITED", limited.outcome());
        assertTrue(limited.retryAfterSeconds() > 0);
        account("dave@demo", "50.00");
        assertEquals("SETTLED", ingest(packet("dave@demo", "bob@demo", "1.00", nonce(), now())).outcome());
    }

    @Test
    void internal_failures_never_leak_details_and_do_not_burn_the_packet() {
        MeshPacket p = packet("alice@demo", "bob@demo", "10.00", nonce(), now());
        ledger.failOnInsert = new RuntimeException("jdbc:h2 password=hunter2 /var/secret/db.mv.db");
        IngestResult r = ingest(p);
        assertEquals("ERROR", r.outcome());
        assertFalse(r.toString().contains("hunter2"));
        assertFalse(r.toString().contains("/var/secret"));
        assertEquals(ErrorCodeNames.INTERNAL, r.toErrorCode().name());

        ledger.failOnInsert = null; // fault cleared: the SAME request now works
        assertEquals("SETTLED", ingest(p).outcome());
    }

    @Test
    void transient_database_failure_means_retry_later_and_a_retry_succeeds() {
        MeshPacket p = packet("alice@demo", "bob@demo", "10.00", nonce(), now());
        ledger.failOnInsert = new ConcurrencyFailureException("lock timeout");
        IngestResult r = ingest(p);
        assertEquals("RETRY_LATER", r.outcome());
        assertEquals(503, r.toErrorCode().httpStatus());
        assertEquals(bd("1000.00"), balance("alice@demo"));

        ledger.failOnInsert = null;
        assertEquals("SETTLED", ingest(p).outcome(), "nothing was claimed by the failed attempt");
    }

    @Test
    void request_ids_and_bridge_ids_are_sanitised() {
        MeshPacket p = packet("alice@demo", "bob@demo", "1.00", nonce(), now());
        IngestResult r = bridge.ingest(p, "evil\nforged log line", 9999);
        assertEquals("SETTLED", r.outcome());
        assertEquals("unknown", ledger.txs.get(0).getBridgeNodeId());
        assertEquals(32, ledger.txs.get(0).getHopCount(), "hop count clamped");
    }

    // ------------------------------------------------------------------ transactional outbox

    @Test
    void a_settled_payment_writes_exactly_one_PaymentSettled_event_for_that_transaction() {
        IngestResult r = ingest(packet("alice@demo", "bob@demo", "100.00", nonce(), now()));
        assertEquals(1, outbox.events.size());
        var e = outbox.events.get(0);
        assertEquals("PaymentSettled", e.eventType());
        assertEquals(r.transactionId().longValue(), e.transactionId());
        assertEquals("100.00", e.amount());
        assertEquals("SETTLED", e.status());
    }

    @Test
    void a_rejected_payment_writes_a_PaymentRejected_event_with_the_reason() {
        ingest(packet("alice@demo", "bob@demo", "5000.00", nonce(), now()));
        assertEquals(1, outbox.events.size());
        assertEquals("PaymentRejected", outbox.events.get(0).eventType());
        assertEquals("INSUFFICIENT_FUNDS", outbox.events.get(0).failureReason());
    }

    @Test
    void duplicates_and_invalid_requests_write_no_events() {
        MeshPacket p = packet("alice@demo", "bob@demo", "10.00", nonce(), now());
        ingest(p); ingest(p); ingest(p);
        PaymentInstruction forged = new PaymentInstruction("alice@demo", "bob@demo", bd("1.00"), null, nonce(), now());
        forged.setSignature(PaymentSigner.sign(forged, PaymentSigner.generateKeyPair().getPrivate()));
        ingest(wrap(forged));
        ingest(packet("alice@demo", "bob@demo", "1.00", nonce(), now() - 2 * 86_400_000L));
        assertEquals(1, outbox.events.size(), "one payment, one event");
    }

    @Test
    void twenty_racing_duplicates_still_produce_exactly_one_event() throws Exception {
        MeshPacket p = packet("alice@demo", "bob@demo", "100.00", nonce(), now());
        List<Callable<String>> tasks = new ArrayList<>();
        for (int i = 0; i < 20; i++) tasks.add(() -> ingest(p).outcome());
        runAll(tasks);
        assertEquals(1, outbox.events.size());
    }

    // ------------------------------------------------------------------ races

    @Test
    void twenty_threads_delivering_the_same_packet_settle_exactly_once() throws Exception {
        MeshPacket p = packet("alice@demo", "bob@demo", "100.00", nonce(), now());
        List<Callable<String>> tasks = new ArrayList<>();
        for (int i = 0; i < 20; i++) tasks.add(() -> ingest(p).outcome());
        List<String> outcomes = runAll(tasks);
        assertEquals(1, outcomes.stream().filter("SETTLED"::equals).count());
        assertEquals(19, outcomes.stream().filter("DUPLICATE_DROPPED"::equals).count());
        assertEquals(bd("900.00"), balance("alice@demo"));
        assertEquals(1, ledger.txs.size());
    }

    @Test
    void twenty_re_encrypted_retries_racing_settle_exactly_once() throws Exception {
        PaymentInstruction i = signed("alice@demo", "bob@demo", "100.00", nonce(), now());
        List<Callable<String>> tasks = new ArrayList<>();
        for (int k = 0; k < 20; k++) { MeshPacket own = wrap(i); tasks.add(() -> ingest(own).outcome()); }
        List<String> outcomes = runAll(tasks);
        assertEquals(1, outcomes.stream().filter("SETTLED"::equals).count());
        assertEquals(19, outcomes.stream().filter("DUPLICATE_DROPPED"::equals).count());
        assertEquals(bd("900.00"), balance("alice@demo"));
    }

    @Test
    void concurrent_distinct_payments_never_overspend() throws Exception {
        List<Callable<String>> tasks = new ArrayList<>();
        for (int k = 0; k < 30; k++) {
            MeshPacket p = packet("alice@demo", "bob@demo", "100.00", nonce(), now());
            tasks.add(() -> ingest(p).outcome());
        }
        List<String> outcomes = runAll(tasks);
        assertEquals(10, outcomes.stream().filter("SETTLED"::equals).count());
        assertEquals(20, outcomes.stream().filter("REJECTED"::equals).count());
        assertEquals(bd("0.00"), balance("alice@demo"));
        assertEquals(bd("1000.00"), balance("bob@demo"));
    }

    // ------------------------------------------------------------------ helpers

    private IngestResult ingest(MeshPacket p) { return bridge.ingest(p, "bridge-1", 1); }

    private static final class ErrorCodeNames { static final String INTERNAL = "INTERNAL_ERROR"; }

    private long now() { return System.currentTimeMillis(); }
    private String nonce() { return UUID.randomUUID().toString(); }
    private BigDecimal bd(String s) { return new BigDecimal(s); }

    private BigDecimal balance(String vpa) {
        synchronized (ledger) { return ledger.accounts.get(vpa).getBalance(); }
    }

    private List<AuditEventType> auditTypes() {
        synchronized (ledger) { return ledger.audits.stream().map(AuditEvent::getEventType).toList(); }
    }

    private void account(String vpa, String balance) {
        KeyPair kp = PaymentSigner.generateKeyPair();
        devices.put(vpa, kp);
        Account a = new Account(vpa, vpa, new BigDecimal(balance));
        a.setDevicePublicKey(PaymentSigner.encodePublicKey(kp.getPublic()));
        synchronized (ledger) { ledger.accounts.put(vpa, a); }
    }

    private PaymentInstruction signed(String from, String to, String amount, String nonce, long at) {
        PaymentInstruction p = new PaymentInstruction(from, to, new BigDecimal(amount), null, nonce, at);
        p.setSignature(PaymentSigner.sign(p, devices.get(from).getPrivate()));
        return p;
    }

    private MeshPacket wrap(PaymentInstruction i) {
        MeshPacket m = new MeshPacket();
        m.setPacketId(UUID.randomUUID().toString());
        m.setTtl(5);
        m.setCreatedAt(System.currentTimeMillis());
        m.setKeyId(ring.currentKeyId());
        m.setCiphertext(crypto.encrypt(i, ring.currentPublicKey(), ring.currentKeyId()));
        return m;
    }

    private MeshPacket packet(String from, String to, String amount, String nonce, long at) {
        return wrap(signed(from, to, amount, nonce, at));
    }

    private static List<String> runAll(List<Callable<String>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        try {
            CountDownLatch ready = new CountDownLatch(tasks.size()), go = new CountDownLatch(1);
            List<Future<String>> fs = new ArrayList<>();
            for (Callable<String> t : tasks) fs.add(pool.submit(() -> { ready.countDown(); go.await(); return t.call(); }));
            ready.await(10, TimeUnit.SECONDS);
            go.countDown();
            List<String> out = new ArrayList<>();
            for (Future<String> f : fs) out.add(f.get(30, TimeUnit.SECONDS));
            return out;
        } finally { pool.shutdownNow(); }
    }

    // ------------------------------------------------------------------ fake repositories

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, InvocationHandler h) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, h);
    }

    private InvocationHandler accountHandler() {
        return (proxy, m, a) -> {
            synchronized (ledger) {
                switch (m.getName()) {
                    case "findById": return Optional.ofNullable(ledger.accounts.get((String) a[0]));
                    case "existsById": return ledger.accounts.containsKey((String) a[0]);
                    case "lockByVpa": return ledger.accounts.containsKey((String) a[0]) ? Optional.of((String) a[0]) : Optional.empty();
                    case "debitIfSufficient": {
                        Account acc = ledger.accounts.get((String) a[0]);
                        BigDecimal amt = (BigDecimal) a[1];
                        if (acc == null || acc.getBalance().compareTo(amt) < 0) return 0;
                        acc.setBalance(acc.getBalance().subtract(amt));
                        return 1;
                    }
                    case "credit": {
                        Account acc = ledger.accounts.get((String) a[0]);
                        if (acc == null) return 0;
                        acc.setBalance(acc.getBalance().add((BigDecimal) a[1]));
                        return 1;
                    }
                    case "count": return (long) ledger.accounts.size();
                    case "save": return a[0];
                    default: throw new UnsupportedOperationException(m.getName());
                }
            }
        };
    }

    private InvocationHandler txHandler() {
        return (proxy, m, a) -> {
            synchronized (ledger) {
                switch (m.getName()) {
                    case "findByPacketHash":
                        return ledger.txs.stream().filter(t -> t.getPacketHash().equals(a[0])).findFirst();
                    case "findBySenderVpaAndNonce":
                        return ledger.txs.stream()
                                .filter(t -> t.getSenderVpa().equals(a[0]) && t.getNonce().equals(a[1])).findFirst();
                    case "saveAndFlush": {
                        if (ledger.failOnInsert != null) throw ledger.failOnInsert;
                        Transaction t = (Transaction) a[0];
                        for (Transaction e : ledger.txs) {   // the UNIQUE constraints
                            if (e.getPacketHash().equals(t.getPacketHash())
                                    || (e.getSenderVpa().equals(t.getSenderVpa()) && e.getNonce().equals(t.getNonce()))) {
                                throw new DataIntegrityViolationException("unique constraint violated");
                            }
                        }
                        Field id = Transaction.class.getDeclaredField("id");
                        id.setAccessible(true);
                        id.set(t, ledger.ids.getAndIncrement());
                        ledger.txs.add(t);
                        return t;
                    }
                    case "count": return (long) ledger.txs.size();
                    default: throw new UnsupportedOperationException(m.getName());
                }
            }
        };
    }

    private InvocationHandler auditHandler() {
        return (proxy, m, a) -> {
            synchronized (ledger) {
                if (m.getName().equals("save")) { ledger.audits.add((AuditEvent) a[0]); return a[0]; }
                throw new UnsupportedOperationException(m.getName());
            }
        };
    }
}
