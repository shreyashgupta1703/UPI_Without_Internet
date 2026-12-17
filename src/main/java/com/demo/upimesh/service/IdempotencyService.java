package com.demo.upimesh.service;

import com.demo.upimesh.model.Transaction;
import com.demo.upimesh.model.TransactionRepository;
import org.springframework.stereotype.Service;

import java.util.Optional;

/**
 * IDEMPOTENCY lookups. The records live in the database (the transactions table), NOT in memory.
 *
 * Two independent idempotency keys, both enforced by UNIQUE constraints:
 *   1. packet hash     = SHA-256(ciphertext): the same packet delivered by many bridges / retried
 *   2. (sender, nonce) = the signed payment intent: survives the client re-encrypting a retry
 *
 * These methods are only the FAST PATH that avoids needless work. They are not what makes the system
 * correct: two threads can both miss here, and then the UNIQUE constraint picks exactly one winner
 * when they INSERT (see SettlementService). The previous in-memory claim map was removed because it
 * was consumed BEFORE settlement, so a crash or transient error permanently lost the payment.
 */
@Service
public class IdempotencyService {

    private final TransactionRepository txs;

    public IdempotencyService(TransactionRepository txs) {
        this.txs = txs;
    }

    public Optional<Transaction> findByPacketHash(String packetHash) {
        return txs.findByPacketHash(packetHash);
    }

    public Optional<Transaction> findByIntent(String senderVpa, String nonce) {
        return txs.findBySenderVpaAndNonce(senderVpa, nonce);
    }

    /** Number of durable idempotency records (one per processed payment). */
    public long size() {
        return txs.count();
    }
}
