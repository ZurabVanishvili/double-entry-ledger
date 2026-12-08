package io.github.zurabvanishvili.ledger.transfers;

import java.time.Instant;
import java.util.UUID;

record TransferView(UUID id, UUID journalTransactionId, UUID fromAccountId, UUID toAccountId, long amount,
        String currency, String reference, String status, UUID reversalTransactionId, Instant createdAt,
        Instant reversedAt) {
}
