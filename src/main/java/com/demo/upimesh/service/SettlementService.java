package com.demo.upimesh.service;

import com.demo.upimesh.core.TransactionStatus;
import com.demo.upimesh.events.OutboxWriter;
import com.demo.upimesh.events.PaymentEvent;
import com.demo.upimesh.model.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;

/**
 * The money path. ONE database transaction per payment:
 *
 *   1. Lock both account rows with SELECT ... FOR UPDATE in SORTED vpa order
 *        -> concurrent A->B and B->A transfers acquire locks in the same order, so no deadlock.
 *        -> done BEFORE the insert: PostgreSQL's foreign-key key-share locks would otherwise deadlock.
 *   2. INSERT the transaction row (status AUTHENTICATED) and flush.
 *        -> the UNIQUE(packet_hash) and UNIQUE(sender_vpa, nonce) constraints decide races between
 *           concurrent identical requests. The loser gets a DataIntegrityViolationException, the whole
 *           transaction rolls back, and the caller resolves it to "duplicate" (see BridgeIngestionService).
 *   3. Atomic conditional debit:  UPDATE ... SET balance = balance - :amt WHERE balance >= :amt
 *        -> check and write are one statement; 0 rows updated means insufficient funds.
 *        -> CHECK (balance >= 0) in the schema is the final backstop.
 *   4. Credit the receiver.
 *   5. Move the transaction to SETTLED. Every status change goes through the state machine and writes
 *      an audit row IN THE SAME TRANSACTION.
 *   6. Write the PaymentSettled / PaymentRejected event to the transactional outbox, in the same transaction.
 *      A relay publishes it to Kafka later (see events.OutboxRelay).
 *
 * If anything throws, debit, credit, status and audit rows roll back together: no money is created or
 * destroyed, and the client can safely retry the same request.
 *
 * Insufficient funds is a business outcome, not an error: the row is committed as REJECTED so a retry
 * of the same payment returns the same answer instead of re-evaluating against a different balance.
 */
@Service
public class SettlementService {

    private final AccountRepository accounts;
    private final TransactionRepository txs;
    private final AuditService audit;
    private final OutboxWriter outbox;

    public SettlementService(AccountRepository accounts, TransactionRepository txs, AuditService audit,
                             OutboxWriter outbox) {
        this.accounts = accounts;
        this.txs = txs;
        this.audit = audit;
        this.outbox = outbox;
    }

    @Transactional
    public Transaction settle(SettlementCommand c) {
        PaymentInstruction p = c.instruction();
        BigDecimal amount = p.getAmount().setScale(2, RoundingMode.UNNECESSARY);

        // Existence pre-check, so that a later DataIntegrityViolationException can only mean
        // "unique constraint lost a race" and never "foreign key to a missing account".
        if (!accounts.existsById(p.getSenderVpa())) throw new PaymentRejectedException("UNKNOWN_SENDER");
        if (!accounts.existsById(p.getReceiverVpa())) throw new PaymentRejectedException("UNKNOWN_RECEIVER");

        // 1. Row locks in canonical order, BEFORE the insert.
        //    On PostgreSQL the INSERT below takes FOR KEY SHARE locks on both account rows (foreign keys).
        //    If two transactions inserted first and locked second, each would hold a key-share lock the
        //    other needs for FOR UPDATE: a deadlock (found by running the ledger contract on a real
        //    PostgreSQL; H2 does not behave this way). Locking first also means duplicate requests queue
        //    on the sender's row and are then rejected by the unique constraint.
        List<String> order = Arrays.asList(p.getSenderVpa(), p.getReceiverVpa());
        order.sort(String::compareTo);
        for (String vpa : order) {
            accounts.lockByVpa(vpa).orElseThrow(() -> new IllegalStateException("account vanished while locking"));
        }

        // 2. The arbiter insert: UNIQUE(packet_hash) and UNIQUE(sender_vpa, nonce) decide the winner.
        Transaction tx = txs.saveAndFlush(Transaction.authenticated(
                c.packetHash(), p.getSenderVpa(), p.getReceiverVpa(), amount,
                Instant.ofEpochMilli(p.getSignedAt()), c.bridgeNodeId(), c.hopCount(),
                p.getNonce(), c.fingerprint(), c.packetId(), c.keyId()));
        audit.record(AuditEventType.TRANSACTION_CREATED, tx.getId(), c.packetHash(), c.requestId(),
                null, TransactionStatus.AUTHENTICATED, null, c.bridgeNodeId(), "hops=" + c.hopCount());

        advance(tx, TransactionStatus.VALIDATED, c, null);

        advance(tx, TransactionStatus.PROCESSING, c, null);

        // 3. Atomic conditional debit.
        if (accounts.debitIfSufficient(p.getSenderVpa(), amount) == 0) {
            tx.markFailed("INSUFFICIENT_FUNDS");
            advance(tx, TransactionStatus.REJECTED, c, "INSUFFICIENT_FUNDS");
            audit.record(AuditEventType.TRANSACTION_REJECTED, tx.getId(), c.packetHash(), c.requestId(),
                    TransactionStatus.PROCESSING, TransactionStatus.REJECTED, "INSUFFICIENT_FUNDS", c.bridgeNodeId(), null);
            // Transactional outbox: the event commits (or rolls back) together with the rejection. See OutboxWriter.
            outbox.write(PaymentEvent.of(PaymentEvent.REJECTED, tx));
            return tx;
        }

        // 4. Credit. Exactly one row must change, otherwise abort everything (rollback undoes the debit).
        if (accounts.credit(p.getReceiverVpa(), amount) != 1) {
            throw new IllegalStateException("credit did not affect exactly one row");
        }

        // 5. Done.
        advance(tx, TransactionStatus.SETTLED, c, null);
        audit.record(AuditEventType.TRANSACTION_SETTLED, tx.getId(), c.packetHash(), c.requestId(),
                TransactionStatus.PROCESSING, TransactionStatus.SETTLED, null, c.bridgeNodeId(), null);
        // Transactional outbox: the event commits (or rolls back) together with the debit and credit.
        // Kafka is NOT involved here, so a broker outage can never fail or roll back a payment.
        outbox.write(PaymentEvent.of(PaymentEvent.SETTLED, tx));
        return tx;
    }

    private void advance(Transaction tx, TransactionStatus to, SettlementCommand c, String reason) {
        TransactionStatus from = tx.getStatus();
        tx.transitionTo(to); // throws IllegalStateTransitionException on an illegal move
        audit.record(AuditEventType.STATE_TRANSITION, tx.getId(), c.packetHash(), c.requestId(),
                from, to, reason, c.bridgeNodeId(), null);
    }
}
