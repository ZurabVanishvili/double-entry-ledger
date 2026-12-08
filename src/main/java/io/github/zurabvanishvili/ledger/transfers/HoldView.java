package io.github.zurabvanishvili.ledger.transfers;

import java.time.Instant;
import java.util.UUID;

record HoldView(UUID id, UUID payerAccountId, UUID payeeAccountId, long amount, String currency, String status,
        Long capturedAmount, UUID captureTransactionId, Instant expiresAt, Instant createdAt, Instant closedAt) {
}
