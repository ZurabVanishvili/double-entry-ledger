package io.github.zurabvanishvili.ledger.common;

/** A versioned row changed between read and write; the whole database transaction must be retried. */
public class OptimisticConflictException extends RuntimeException {

    public OptimisticConflictException(String message) {
        super(message);
    }
}
