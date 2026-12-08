package io.github.zurabvanishvili.ledger.ledger;

import java.util.UUID;

record BalanceRow(UUID accountId, int shard, boolean allowsNegative, long balance, long reserved, long version) {

    BalanceKey key() {
        return new BalanceKey(accountId, shard);
    }

    long available() {
        return balance - reserved;
    }
}
