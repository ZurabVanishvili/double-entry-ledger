package io.github.zurabvanishvili.ledger.ledger;

import java.time.Instant;
import java.util.UUID;

record StatementLine(long postingId, UUID transactionId, TransactionKind kind, long amount, Instant postedAt,
        String description) {
}
