package com.demo.upimesh.service;

import com.demo.upimesh.api.ErrorCode;
import com.demo.upimesh.core.*;
import com.demo.upimesh.crypto.CryptoException;
import com.demo.upimesh.crypto.HybridCryptoService;
import com.demo.upimesh.crypto.PayloadFormatException;
import com.demo.upimesh.model.*;
import com.demo.upimesh.ratelimit.AbuseProtection;
import com.demo.upimesh.ratelimit.RateDecision;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.security.PublicKey;
import java.time.Clock;
import java.util.Optional;
import java.util.UUID;

/**
 * The ingestion pipeline. Each concern is a separate, ordered gate:
 *
 *   0  size / format bounds (Bean Validation at the controller)
 *   1  IDEMPOTENCY fast path    packet hash already processed? -> return the original result
 *   2  INTEGRITY (envelope)     AES-GCM tag + RSA-OAEP: decrypt, any tampering => reject
 *   3  payload FORMAT           strict syntax checks (needed before canonicalising)
 *   4  AUTHENTICATION           Ed25519 signature against the sender account's registered device key
 *   5  REPLAY: freshness        signedAt within [now - maxAge, now + clockSkew]
 *   6  per-sender rate limit    only after authentication, so it cannot be burned by forgers
 *   7  business validation      amount range, self-transfer
 *   8  IDEMPOTENCY by intent    (sender, nonce) seen before? same content => duplicate; different => conflict
 *   9  SETTLEMENT               one DB transaction; UNIQUE constraints arbitrate concurrent races
 *
 * Nothing is "claimed" before step 9 commits, so a failure at any point leaves the system exactly as
 * it was and the client can retry the same request.
 *
 * Outcomes (IngestResult.outcome): SETTLED, REJECTED, DUPLICATE_DROPPED, INVALID, CONFLICT,
 * RATE_LIMITED, RETRY_LATER, ERROR.
 */
@Service
public class BridgeIngestionService {

    private static final Logger log = LoggerFactory.getLogger(BridgeIngestionService.class);

    public record IngestResult(String outcome, String packetHash, String reason, Long transactionId,
                               String status, Long retryAfterSeconds, String requestId) {

        /** null for outcomes that are a normal, successfully processed result. */
        public ErrorCode toErrorCode() {
            return switch (outcome) {
                case "INVALID" -> ErrorCode.valueOf(reason);
                case "CONFLICT" -> ErrorCode.IDEMPOTENCY_CONFLICT;
                case "RATE_LIMITED" -> ErrorCode.RATE_LIMITED;
                case "RETRY_LATER" -> ErrorCode.TEMPORARILY_UNAVAILABLE;
                case "ERROR" -> ErrorCode.INTERNAL_ERROR;
                default -> null;
            };
        }
    }

    private final HybridCryptoService crypto;
    private final AccountRepository accounts;
    private final IdempotencyService idempotency;
    private final SettlementService settlement;
    private final AuditService audit;
    private final FreshnessPolicy freshness;
    private final AbuseProtection protection;
    private final OpsMetrics metrics;
    private final Clock clock;
    private final BigDecimal maxAmount;

    public BridgeIngestionService(HybridCryptoService crypto, AccountRepository accounts,
                                  IdempotencyService idempotency, SettlementService settlement,
                                  AuditService audit, FreshnessPolicy freshness,
                                  AbuseProtection protection, OpsMetrics metrics, Clock clock,
                                  @Value("${upi.mesh.max-amount:100000.00}") BigDecimal maxAmount) {
        this.crypto = crypto;
        this.accounts = accounts;
        this.idempotency = idempotency;
        this.settlement = settlement;
        this.audit = audit;
        this.freshness = freshness;
        this.protection = protection;
        this.metrics = metrics;
        this.clock = clock;
        this.maxAmount = maxAmount;
    }

    public IngestResult ingest(MeshPacket packet, String bridgeNodeId, int hopCount) {
        return ingest(packet, bridgeNodeId, hopCount, null);
    }

    public IngestResult ingest(MeshPacket packet, String bridgeNodeId, int hopCount, String clientIp) {
        long t0 = System.nanoTime();
        String requestId = MDC.get("requestId");
        if (requestId == null) requestId = UUID.randomUUID().toString();
        String node = InputSanitizer.safeId(bridgeNodeId, "unknown");
        int hops = InputSanitizer.clampHops(hopCount);

        IngestResult r;
        try {
            r = process(packet, node, hops, clientIp, requestId);
        } catch (RuntimeException e) {
            // Last-resort guard: never let an unexpected exception escape with details.
            log.error("event=ingest_unexpected_error requestId={} errorClass={}", requestId, e.getClass().getSimpleName(), e);
            metrics.increment("ingest.error");
            r = new IngestResult("ERROR", null, ErrorCode.INTERNAL_ERROR.name(), null, null, null, requestId);
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        metrics.observeLatency("ingest", ms);
        metrics.increment("ingest.outcome." + r.outcome().toLowerCase());
        log.info("event=ingest outcome={} reason={} txId={} packet={} bridge={} latencyMs={}",
                r.outcome(), r.reason(), r.transactionId(), abbrev(r.packetHash()), node, ms);
        return r;
    }

    private IngestResult process(MeshPacket packet, String node, int hops, String ip, String requestId) {
        final String hash = crypto.hashCiphertext(packet.getCiphertext());

        // 1. IDEMPOTENCY fast path
        Optional<Transaction> seen = idempotency.findByPacketHash(hash);
        if (seen.isPresent()) {
            return duplicate(seen.get(), hash, "PACKET_HASH", node, requestId);
        }

        // 2. INTEGRITY of the envelope
        PaymentInstruction p;
        try {
            p = crypto.decrypt(packet.getCiphertext(), packet.getKeyId());
        } catch (PayloadFormatException e) {
            return invalid(ErrorCode.MALFORMED_PAYLOAD, AuditEventType.MALFORMED_PAYLOAD, hash, ip, node, requestId, null, true);
        } catch (CryptoException e) {
            return invalid(ErrorCode.INVALID_PACKET, AuditEventType.DECRYPTION_FAILED, hash, ip, node, requestId, null, true);
        }

        // 3. payload FORMAT
        Optional<PaymentValidator.Violation> format = PaymentValidator.checkFormat(p);
        if (format.isPresent()) {
            return invalid(ErrorCode.MALFORMED_PAYLOAD, AuditEventType.VALIDATION_FAILED, hash, ip, node, requestId,
                    "format=" + format.get(), true);
        }

        // 4. AUTHENTICATION: signature by the sender's registered device key.
        //    Unknown sender / no key registered / bad signature are indistinguishable to the caller.
        Optional<PublicKey> deviceKey = deviceKey(p.getSenderVpa());
        if (deviceKey.isEmpty() || !PaymentSigner.verify(p, deviceKey.get())) {
            return invalid(ErrorCode.INVALID_SIGNATURE, AuditEventType.SIGNATURE_INVALID, hash, ip, node, requestId, null, true);
        }

        // 5. REPLAY protection: freshness (signedAt is authentic now, because the signature covers it)
        FreshnessPolicy.Result fresh = freshness.check(p.getSignedAt(), clock.millis());
        if (fresh == FreshnessPolicy.Result.STALE) {
            return invalid(ErrorCode.STALE_PACKET, AuditEventType.STALE_PACKET, hash, ip, node, requestId, null, false);
        }
        if (fresh == FreshnessPolicy.Result.FUTURE_DATED) {
            return invalid(ErrorCode.FUTURE_DATED, AuditEventType.FUTURE_DATED, hash, ip, node, requestId, null, false);
        }

        // 6. per-sender rate limit (authenticated senders only)
        RateDecision rate = protection.admitSender(p.getSenderVpa());
        if (!rate.allowed()) {
            auditSafely(AuditEventType.RATE_LIMITED, null, hash, requestId, "SENDER_LIMIT", node, null);
            return new IngestResult("RATE_LIMITED", hash, ErrorCode.RATE_LIMITED.name(), null, null,
                    rate.retryAfterSeconds(), requestId);
        }

        // 7. business validation
        Optional<PaymentValidator.Violation> semantic = PaymentValidator.checkSemantics(p, maxAmount);
        if (semantic.isPresent()) {
            return invalid(ErrorCode.INVALID_PAYMENT, AuditEventType.VALIDATION_FAILED, hash, ip, node, requestId,
                    "rule=" + semantic.get(), false);
        }

        // 8. IDEMPOTENCY by payment intent
        final String fingerprint = PaymentSigner.fingerprint(p);
        Optional<Transaction> sameIntent = idempotency.findByIntent(p.getSenderVpa(), p.getNonce());
        if (sameIntent.isPresent()) {
            return resolveExisting(sameIntent.get(), hash, fingerprint, node, requestId);
        }

        // 9. SETTLEMENT
        SettlementCommand cmd = new SettlementCommand(p, hash, fingerprint, packet.getPacketId(),
                packet.getKeyId(), node, hops, requestId);
        try {
            Transaction tx = settlement.settle(cmd);
            return fromTransaction(tx, hash, requestId);

        } catch (DataIntegrityViolationException e) {
            // Lost a race: a concurrent request with the same packet hash or the same (sender, nonce)
            // committed first and the UNIQUE constraint rejected us. Our transaction rolled back, so
            // nothing of ours was applied. Resolve against the winner.
            Optional<Transaction> winner = idempotency.findByPacketHash(hash)
                    .or(() -> idempotency.findByIntent(p.getSenderVpa(), p.getNonce()));
            if (winner.isPresent()) {
                return resolveExisting(winner.get(), hash, fingerprint, node, requestId);
            }
            log.error("event=integrity_violation_without_winner requestId={} packet={}", requestId, abbrev(hash), e);
            auditSafely(AuditEventType.INTERNAL_ERROR, null, hash, requestId, "INTEGRITY_VIOLATION", node, null);
            return new IngestResult("ERROR", hash, ErrorCode.INTERNAL_ERROR.name(), null, null, null, requestId);

        } catch (PaymentRejectedException e) {
            return invalid(ErrorCode.INVALID_PAYMENT, AuditEventType.VALIDATION_FAILED, hash, ip, node, requestId,
                    "rule=" + e.code(), false);

        } catch (ConcurrencyFailureException e) {
            // Lock timeout / deadlock victim. The transaction rolled back: nothing was applied or "claimed".
            auditSafely(AuditEventType.SETTLEMENT_RETRYABLE_FAILURE, null, hash, requestId,
                    e.getClass().getSimpleName(), node, null);
            return new IngestResult("RETRY_LATER", hash, ErrorCode.TEMPORARILY_UNAVAILABLE.name(), null, null, 1L, requestId);

        } catch (RuntimeException e) {
            log.error("event=settlement_failed requestId={} packet={} errorClass={}",
                    requestId, abbrev(hash), e.getClass().getSimpleName(), e);
            auditSafely(AuditEventType.INTERNAL_ERROR, null, hash, requestId, e.getClass().getSimpleName(), node, null);
            return new IngestResult("ERROR", hash, ErrorCode.INTERNAL_ERROR.name(), null, null, null, requestId);
        }
    }

    // ------------------------------------------------------------------ helpers

    private Optional<PublicKey> deviceKey(String vpa) {
        try {
            return accounts.findById(vpa)
                    .map(Account::getDevicePublicKey)
                    .filter(k -> k != null && !k.isBlank())
                    .map(PaymentSigner::decodePublicKey);
        } catch (IllegalArgumentException e) {
            return Optional.empty(); // corrupt stored key => cannot authenticate => reject
        }
    }

    /** Same payment intent seen before: identical content => idempotent duplicate; different => replay/tamper conflict. */
    private IngestResult resolveExisting(Transaction existing, String hash, String fingerprint,
                                         String node, String requestId) {
        if (existing.getPaymentFingerprint().equals(fingerprint)) {
            return duplicate(existing, hash, "PAYMENT_INTENT", node, requestId);
        }
        metrics.increment("replay.nonce_reuse_conflict");
        auditSafely(AuditEventType.NONCE_REUSE_CONFLICT, existing.getId(), hash, requestId,
                "NONCE_REUSED_WITH_DIFFERENT_CONTENT", node, null);
        return new IngestResult("CONFLICT", hash, ErrorCode.IDEMPOTENCY_CONFLICT.name(), existing.getId(),
                existing.getStatus().name(), null, requestId);
    }

    private IngestResult duplicate(Transaction original, String hash, String matchedBy, String node, String requestId) {
        metrics.increment("ingest.duplicate_detected");
        auditSafely(AuditEventType.DUPLICATE_DETECTED, original.getId(), hash, requestId,
                "MATCHED_BY_" + matchedBy, node, null);
        return new IngestResult("DUPLICATE_DROPPED", hash, null, original.getId(),
                original.getStatus().name(), null, requestId);
    }

    private IngestResult fromTransaction(Transaction tx, String hash, String requestId) {
        if (tx.getStatus() == TransactionStatus.SETTLED) {
            return new IngestResult("SETTLED", hash, null, tx.getId(), tx.getStatus().name(), null, requestId);
        }
        return new IngestResult("REJECTED", hash, tx.getFailureReason(), tx.getId(), tx.getStatus().name(), null, requestId);
    }

    private IngestResult invalid(ErrorCode code, AuditEventType event, String hash, String ip, String node,
                                 String requestId, String metadata, boolean countsAsAttackSignal) {
        if (countsAsAttackSignal) protection.recordIngestFailure(ip);
        metrics.increment("ingest.invalid." + code.name().toLowerCase());
        auditSafely(event, null, hash, requestId, code.name(), node, metadata);
        return new IngestResult("INVALID", hash, code.name(), null, null, null, requestId);
    }

    /** Audit writes for non-state-changing events are best-effort: an audit outage must not break payments. */
    private void auditSafely(AuditEventType type, Long txId, String hash, String requestId,
                             String reason, String node, String metadata) {
        try {
            audit.recordIndependent(type, txId, hash, requestId, reason, node, metadata);
        } catch (RuntimeException e) {
            metrics.increment("audit.write_failed");
            log.error("event=audit_write_failed requestId={} type={} errorClass={}", requestId, type, e.getClass().getSimpleName());
        }
    }

    private static String abbrev(String hash) {
        return hash == null ? "-" : hash.substring(0, Math.min(12, hash.length()));
    }
}
