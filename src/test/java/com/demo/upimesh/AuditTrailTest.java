package com.demo.upimesh;

import com.demo.upimesh.core.TransactionStatus;
import com.demo.upimesh.model.*;
import com.demo.upimesh.service.BridgeIngestionService;
import com.demo.upimesh.service.BridgeIngestionService.IngestResult;
import com.demo.upimesh.service.DemoService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.math.BigDecimal;
import java.util.List;

import static com.demo.upimesh.TestFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

/** The audit trail must explain: why a payment failed, whether it was retried, how its state changed. */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:audit;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000")
class AuditTrailTest {

    @Autowired private DemoService demo;
    @Autowired private BridgeIngestionService bridge;
    @Autowired private AuditEventRepository audit;

    @Test
    void a_settled_payment_records_every_state_change_in_order() {
        Account a = newAccount(demo, "alice", "100.00"), b = newAccount(demo, "bob", "0.00");
        IngestResult r = bridge.ingest(demo.createPacket(a.getVpa(), b.getVpa(), new BigDecimal("10.00"), null, 5), "bridge-1", 2);

        List<AuditEvent> events = audit.findByTransactionIdOrderByIdAsc(r.transactionId());
        assertEquals(List.of(AuditEventType.TRANSACTION_CREATED, AuditEventType.STATE_TRANSITION,
                        AuditEventType.STATE_TRANSITION, AuditEventType.STATE_TRANSITION, AuditEventType.TRANSACTION_SETTLED),
                events.stream().map(AuditEvent::getEventType).toList());
        assertEquals(List.of(TransactionStatus.AUTHENTICATED, TransactionStatus.VALIDATED, TransactionStatus.PROCESSING,
                        TransactionStatus.SETTLED, TransactionStatus.SETTLED),
                events.stream().map(AuditEvent::getToStatus).toList());
        assertTrue(events.stream().allMatch(e -> e.getRequestId() != null && e.getPacketHash().equals(r.packetHash())));
    }

    @Test
    void a_rejected_payment_records_why() {
        Account a = newAccount(demo, "alice", "5.00"), b = newAccount(demo, "bob", "0.00");
        IngestResult r = bridge.ingest(demo.createPacket(a.getVpa(), b.getVpa(), new BigDecimal("10.00"), null, 5), "bridge-1", 2);

        List<AuditEvent> events = audit.findByTransactionIdOrderByIdAsc(r.transactionId());
        assertTrue(events.stream().anyMatch(e -> e.getEventType() == AuditEventType.TRANSACTION_REJECTED
                && "INSUFFICIENT_FUNDS".equals(e.getReasonCode())));
        assertEquals(TransactionStatus.REJECTED, events.get(events.size() - 1).getToStatus());
    }

    @Test
    void retries_and_duplicates_are_visible_on_the_original_transaction() {
        Account a = newAccount(demo, "alice", "100.00"), b = newAccount(demo, "bob", "0.00");
        MeshPacket p = demo.createPacket(a.getVpa(), b.getVpa(), new BigDecimal("10.00"), null, 5);
        IngestResult first = bridge.ingest(p, "bridge-1", 1);
        bridge.ingest(p, "bridge-2", 3);
        bridge.ingest(p, "bridge-3", 4);

        long dups = audit.findByTransactionIdOrderByIdAsc(first.transactionId()).stream()
                .filter(e -> e.getEventType() == AuditEventType.DUPLICATE_DETECTED).count();
        assertEquals(2, dups);
    }

    @Test
    void audit_rows_contain_no_secrets() {
        Account a = newAccount(demo, "alice", "100.00"), b = newAccount(demo, "bob", "0.00");
        MeshPacket p = demo.createPacket(a.getVpa(), b.getVpa(), new BigDecimal("10.00"), "1234", 5);
        IngestResult r = bridge.ingest(p, "bridge-1", 1);
        for (AuditEvent e : audit.findByTransactionIdOrderByIdAsc(r.transactionId())) {
            String all = String.valueOf(e.getMetadata()) + e.getReasonCode() + e.getBridgeNodeId();
            assertFalse(all.contains(p.getCiphertext()));
            assertFalse(all.contains("1234"));
            assertFalse(all.contains(a.getDevicePublicKey()));
        }
    }
}
