package io.github.zurabvanishvili.ledger.accounts;

import java.time.Instant;
import java.util.UUID;

/** Immutable account metadata exposed to other modules. */
public record AccountInfo(UUID id, String name, AccountType type, String currency, int balanceShards,
        Instant createdAt) {

    public boolean hot() {
        return balanceShards > 1;
    }
}
