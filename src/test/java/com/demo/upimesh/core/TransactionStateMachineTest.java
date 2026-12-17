package com.demo.upimesh.core;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static com.demo.upimesh.core.TransactionStatus.*;
import static org.junit.jupiter.api.Assertions.*;

class TransactionStateMachineTest {

    private static final Set<String> LEGAL = Set.of(
            "AUTHENTICATED>VALIDATED", "AUTHENTICATED>REJECTED",
            "VALIDATED>PROCESSING", "VALIDATED>REJECTED",
            "PROCESSING>SETTLED", "PROCESSING>REJECTED");

    @Test
    void happy_path_is_allowed() {
        TransactionStateMachine.requireTransition(AUTHENTICATED, VALIDATED);
        TransactionStateMachine.requireTransition(VALIDATED, PROCESSING);
        TransactionStateMachine.requireTransition(PROCESSING, SETTLED);
    }

    @Test
    void exhaustively_only_the_listed_transitions_are_legal() {
        for (TransactionStatus from : values()) {
            for (TransactionStatus to : values()) {
                boolean expected = LEGAL.contains(from + ">" + to);
                assertEquals(expected, TransactionStateMachine.canTransition(from, to), from + " -> " + to);
            }
        }
    }

    @Test
    void a_completed_transaction_can_never_go_back() {
        assertThrows(IllegalStateTransitionException.class,
                () -> TransactionStateMachine.requireTransition(SETTLED, PROCESSING));
        assertThrows(IllegalStateTransitionException.class,
                () -> TransactionStateMachine.requireTransition(SETTLED, AUTHENTICATED));
        assertThrows(IllegalStateTransitionException.class,
                () -> TransactionStateMachine.requireTransition(REJECTED, PROCESSING));
        assertThrows(IllegalStateTransitionException.class,
                () -> TransactionStateMachine.requireTransition(SETTLED, REJECTED), "settled money cannot be 'un-settled' by a retry");
        assertThrows(IllegalStateTransitionException.class,
                () -> TransactionStateMachine.requireTransition(REJECTED, SETTLED), "a rejected payment cannot be resurrected");
    }

    @Test
    void no_self_transitions_and_null_safety() {
        for (TransactionStatus s : values()) assertFalse(TransactionStateMachine.canTransition(s, s));
        assertFalse(TransactionStateMachine.canTransition(null, SETTLED));
        assertFalse(TransactionStateMachine.canTransition(SETTLED, null));
    }

    @Test
    void terminal_states_have_no_exits() {
        assertTrue(SETTLED.isTerminal());
        assertTrue(REJECTED.isTerminal());
        assertFalse(PROCESSING.isTerminal());
        assertTrue(TransactionStateMachine.allowedFrom(SETTLED).isEmpty());
    }
}
