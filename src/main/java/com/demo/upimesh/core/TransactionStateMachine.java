package com.demo.upimesh.core;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

import static com.demo.upimesh.core.TransactionStatus.*;

/**
 * The single source of truth for which status changes are legal. Used by the
 * Transaction entity so that no code path can, for example, move a SETTLED
 * payment back to PROCESSING when a retry arrives.
 */
public final class TransactionStateMachine {

    private static final Map<TransactionStatus, Set<TransactionStatus>> ALLOWED =
            new EnumMap<>(TransactionStatus.class);

    static {
        ALLOWED.put(AUTHENTICATED, EnumSet.of(VALIDATED, REJECTED));
        ALLOWED.put(VALIDATED, EnumSet.of(PROCESSING, REJECTED));
        ALLOWED.put(PROCESSING, EnumSet.of(SETTLED, REJECTED));
        ALLOWED.put(SETTLED, EnumSet.noneOf(TransactionStatus.class));
        ALLOWED.put(REJECTED, EnumSet.noneOf(TransactionStatus.class));
    }

    private TransactionStateMachine() {}

    public static boolean canTransition(TransactionStatus from, TransactionStatus to) {
        return from != null && to != null && ALLOWED.get(from).contains(to);
    }

    public static void requireTransition(TransactionStatus from, TransactionStatus to) {
        if (!canTransition(from, to)) {
            throw new IllegalStateTransitionException(from, to);
        }
    }

    public static Set<TransactionStatus> allowedFrom(TransactionStatus from) {
        return EnumSet.copyOf(ALLOWED.get(from).isEmpty()
                ? EnumSet.noneOf(TransactionStatus.class) : ALLOWED.get(from));
    }
}
