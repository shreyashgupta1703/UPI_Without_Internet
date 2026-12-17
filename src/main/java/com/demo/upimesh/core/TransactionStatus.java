package com.demo.upimesh.core;

/**
 * Explicit lifecycle of a payment. A transaction row is only created once the
 * packet has been decrypted AND the sender's signature verified, so the first
 * persisted state is AUTHENTICATED.
 *
 * <pre>
 * AUTHENTICATED -> VALIDATED -> PROCESSING -> SETTLED
 *       |              |            |
 *       +--------------+------------+----> REJECTED
 * </pre>
 *
 * SETTLED and REJECTED are terminal: nothing may move out of them.
 */
public enum TransactionStatus {
    AUTHENTICATED,
    VALIDATED,
    PROCESSING,
    SETTLED,
    REJECTED;

    public boolean isTerminal() {
        return this == SETTLED || this == REJECTED;
    }
}
