package com.demo.upimesh;

import com.demo.upimesh.core.IllegalStateTransitionException;
import com.demo.upimesh.core.TransactionStatus;
import com.demo.upimesh.model.Transaction;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;

import static com.demo.upimesh.core.TransactionStatus.*;
import static org.junit.jupiter.api.Assertions.*;

/** The entity itself refuses illegal state changes (no Spring/DB needed). */
class TransactionLifecycleTest {

    private Transaction tx() {
        return Transaction.authenticated("h", "a@x.y", "b@x.y", new BigDecimal("1.00"), Instant.now(),
                "node", 1, "n", "fp", null, null);
    }

    @Test void starts_authenticated() { assertEquals(AUTHENTICATED, tx().getStatus()); }

    @Test void walks_the_happy_path() {
        Transaction t = tx();
        t.transitionTo(VALIDATED);
        t.transitionTo(PROCESSING);
        t.transitionTo(SETTLED);
        assertEquals(SETTLED, t.getStatus());
    }

    @Test void cannot_skip_states() {
        Transaction t = tx();
        assertThrows(IllegalStateTransitionException.class, () -> t.transitionTo(SETTLED));
        assertThrows(IllegalStateTransitionException.class, () -> t.transitionTo(PROCESSING));
        assertEquals(AUTHENTICATED, t.getStatus(), "a failed transition leaves the state untouched");
    }

    @Test void a_settled_transaction_cannot_be_reprocessed_by_a_retry() {
        Transaction t = tx();
        t.transitionTo(VALIDATED); t.transitionTo(PROCESSING); t.transitionTo(SETTLED);
        assertThrows(IllegalStateTransitionException.class, () -> t.transitionTo(PROCESSING));
        assertThrows(IllegalStateTransitionException.class, () -> t.transitionTo(VALIDATED));
        assertThrows(IllegalStateTransitionException.class, () -> t.transitionTo(REJECTED));
        assertEquals(SETTLED, t.getStatus());
    }

    @Test void rejection_is_terminal_too() {
        Transaction t = tx();
        t.transitionTo(REJECTED);
        assertThrows(IllegalStateTransitionException.class, () -> t.transitionTo(SETTLED));
    }

    @Test void rejection_is_possible_from_every_non_terminal_state() {
        for (TransactionStatus s : new TransactionStatus[]{AUTHENTICATED, VALIDATED, PROCESSING}) {
            Transaction t = tx();
            if (s != AUTHENTICATED) t.transitionTo(VALIDATED);
            if (s == PROCESSING) t.transitionTo(PROCESSING);
            t.transitionTo(REJECTED);
            assertEquals(REJECTED, t.getStatus());
        }
    }
}
