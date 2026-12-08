package io.github.zurabvanishvili.ledger.ledger;

import java.util.Comparator;
import java.util.UUID;

/** Identifies one balance row. */
record BalanceKey(UUID accountId, int shard) {

    /**
     * The global lock order. Lower-case UUID text compares like PostgreSQL's uuid ordering (unsigned bytes), unlike
     * {@link UUID#compareTo}, so Java-side sorting and "ORDER BY account_id, shard" agree.
     */
    static final Comparator<BalanceKey> LOCK_ORDER = Comparator
            .comparing((BalanceKey k) -> k.accountId().toString())
            .thenComparingInt(BalanceKey::shard);
}
