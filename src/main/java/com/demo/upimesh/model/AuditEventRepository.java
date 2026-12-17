package com.demo.upimesh.model;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface AuditEventRepository extends JpaRepository<AuditEvent, Long> {
    List<AuditEvent> findByTransactionIdOrderByIdAsc(Long transactionId);
    List<AuditEvent> findByPacketHashOrderByIdAsc(String packetHash);
    List<AuditEvent> findTop100ByOrderByIdDesc();
    long countByEventType(AuditEventType type);
}
