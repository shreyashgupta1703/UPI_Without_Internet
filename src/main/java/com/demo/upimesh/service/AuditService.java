package com.demo.upimesh.service;

import com.demo.upimesh.core.TransactionStatus;
import com.demo.upimesh.model.AuditEvent;
import com.demo.upimesh.model.AuditEventRepository;
import com.demo.upimesh.model.AuditEventType;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Writes audit events. Two flavours, chosen on purpose:
 *
 *  record(...)            joins the CALLER's database transaction. Used for state changes, so the
 *                         audit row commits or rolls back atomically with the balance update.
 *  recordIndependent(...) always its own transaction. Used for events that have no state change to
 *                         be consistent with (duplicates, replays, bad signatures) and for failures
 *                         whose main transaction was rolled back: these must survive the rollback.
 *
 * Nothing sensitive is accepted here: ids, states and reason codes only.
 */
@Service
public class AuditService {

    private final AuditEventRepository repo;

    public AuditService(AuditEventRepository repo) {
        this.repo = repo;
    }

    @Transactional
    public void record(AuditEventType type, Long transactionId, String packetHash, String requestId,
                       TransactionStatus from, TransactionStatus to, String reason,
                       String bridgeNodeId, String metadata) {
        repo.save(new AuditEvent(type, transactionId, packetHash, requestId, from, to, reason, bridgeNodeId, metadata));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordIndependent(AuditEventType type, Long transactionId, String packetHash, String requestId,
                                  String reason, String bridgeNodeId, String metadata) {
        repo.save(new AuditEvent(type, transactionId, packetHash, requestId, null, null, reason, bridgeNodeId, metadata));
    }
}
