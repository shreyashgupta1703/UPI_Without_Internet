package com.demo.upimesh.core;

public class IllegalStateTransitionException extends IllegalStateException {
    public IllegalStateTransitionException(TransactionStatus from, TransactionStatus to) {
        super("Illegal transaction state transition: " + from + " -> " + to);
    }
}
