package com.demo.upimesh.model;

import com.demo.upimesh.core.TransactionStateMachine;
import com.demo.upimesh.core.TransactionStatus;
import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * Record of every payment that passed authentication (decrypted + signature verified).
 *
 * Database-enforced invariants (see V2 migration):
 *   UNIQUE(packet_hash)          same ciphertext => at most one transaction
 *   UNIQUE(sender_vpa, nonce)    same signed payment intent => at most one transaction
 *   FK sender/receiver -> accounts, CHECK(amount > 0), CHECK(sender <> receiver), CHECK(status IN ...)
 *
 * The status can only change through transitionTo(), which consults the explicit
 * TransactionStateMachine - there is deliberately no public setStatus().
 */
@Entity
@Table(name = "transactions")
public class Transaction {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 64)
    private String packetHash; // SHA-256 hex of the encrypted packet

    @Column(nullable = false)
    private String senderVpa;

    @Column(nullable = false)
    private String receiverVpa;

    @Column(nullable = false, precision = 19, scale = 2)
    private BigDecimal amount;

    @Column(nullable = false)
    private Instant signedAt; // When the sender originally signed it (offline)

    @Column(nullable = false)
    private Instant settledAt; // When the backend finished processing it (creation time until then)

    @Column(nullable = false)
    private String bridgeNodeId; // Which mesh node finally delivered it

    @Column(nullable = false)
    private int hopCount; // How many devices it passed through (informational, client-supplied)

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private TransactionStatus status;

    @Column(nullable = false, length = 64)
    private String nonce; // payment intent id chosen (and signed) by the sender

    @JsonIgnore
    @Column(nullable = false, length = 64)
    private String paymentFingerprint; // SHA-256 of (sender, receiver, amount, nonce)

    @Column(length = 64)
    private String packetId; // advisory gossip id; attacker-controllable, never used for security decisions

    @JsonIgnore
    @Column(length = 32)
    private String keyId;

    @Column(length = 64)
    private String failureReason; // set when REJECTED, e.g. INSUFFICIENT_FUNDS

    @JsonIgnore
    @Version
    private Long version;

    protected Transaction() {} // JPA

    public static Transaction authenticated(String packetHash, String senderVpa, String receiverVpa,
                                            BigDecimal amount, Instant signedAt, String bridgeNodeId,
                                            int hopCount, String nonce, String paymentFingerprint,
                                            String packetId, String keyId) {
        Transaction t = new Transaction();
        t.packetHash = packetHash;
        t.senderVpa = senderVpa;
        t.receiverVpa = receiverVpa;
        t.amount = amount;
        t.signedAt = signedAt;
        t.settledAt = Instant.now();
        t.bridgeNodeId = bridgeNodeId;
        t.hopCount = hopCount;
        t.status = TransactionStatus.AUTHENTICATED;
        t.nonce = nonce;
        t.paymentFingerprint = paymentFingerprint;
        t.packetId = packetId;
        t.keyId = keyId;
        return t;
    }

    /** The ONLY way to change status. Throws IllegalStateTransitionException for illegal moves. */
    public void transitionTo(TransactionStatus next) {
        TransactionStateMachine.requireTransition(this.status, next);
        this.status = next;
        if (next.isTerminal()) {
            this.settledAt = Instant.now();
        }
    }

    public void markFailed(String reason) {
        this.failureReason = reason;
    }

    public Long getId() { return id; }
    public String getPacketHash() { return packetHash; }
    public String getSenderVpa() { return senderVpa; }
    public String getReceiverVpa() { return receiverVpa; }
    public BigDecimal getAmount() { return amount; }
    public Instant getSignedAt() { return signedAt; }
    public Instant getSettledAt() { return settledAt; }
    public String getBridgeNodeId() { return bridgeNodeId; }
    public int getHopCount() { return hopCount; }
    public TransactionStatus getStatus() { return status; }
    public String getNonce() { return nonce; }
    public String getPaymentFingerprint() { return paymentFingerprint; }
    public String getPacketId() { return packetId; }
    public String getKeyId() { return keyId; }
    public String getFailureReason() { return failureReason; }
}
