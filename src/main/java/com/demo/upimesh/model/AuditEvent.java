package com.demo.upimesh.model;

import com.demo.upimesh.core.TransactionStatus;
import jakarta.persistence.*;

import java.time.Instant;

/**
 * Append-only audit record. Holds identifiers, states and reason CODES only: never ciphertext,
 * keys, plaintext payloads, PINs or tokens.
 */
@Entity
@Table(name = "audit_events")
public class AuditEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 40)
    private AuditEventType eventType;

    private Long transactionId;

    @Column(length = 64)
    private String packetHash;

    @Column(length = 64)
    private String requestId;

    @Enumerated(EnumType.STRING)
    @Column(length = 20)
    private TransactionStatus fromStatus;

    @Enumerated(EnumType.STRING)
    @Column(length = 20)
    private TransactionStatus toStatus;

    @Column(length = 64)
    private String reasonCode;

    @Column(length = 64)
    private String bridgeNodeId;

    @Column(length = 1000)
    private String metadata;

    @Column(nullable = false)
    private Instant createdAt;

    protected AuditEvent() {} // JPA

    public AuditEvent(AuditEventType type, Long transactionId, String packetHash, String requestId,
                      TransactionStatus from, TransactionStatus to, String reasonCode,
                      String bridgeNodeId, String metadata) {
        this.eventType = type;
        this.transactionId = transactionId;
        this.packetHash = packetHash;
        this.requestId = requestId;
        this.fromStatus = from;
        this.toStatus = to;
        this.reasonCode = reasonCode;
        this.bridgeNodeId = bridgeNodeId;
        this.metadata = metadata == null ? null : (metadata.length() > 1000 ? metadata.substring(0, 1000) : metadata);
        this.createdAt = Instant.now();
    }

    public Long getId() { return id; }
    public AuditEventType getEventType() { return eventType; }
    public Long getTransactionId() { return transactionId; }
    public String getPacketHash() { return packetHash; }
    public String getRequestId() { return requestId; }
    public TransactionStatus getFromStatus() { return fromStatus; }
    public TransactionStatus getToStatus() { return toStatus; }
    public String getReasonCode() { return reasonCode; }
    public String getBridgeNodeId() { return bridgeNodeId; }
    public String getMetadata() { return metadata; }
    public Instant getCreatedAt() { return createdAt; }
}
