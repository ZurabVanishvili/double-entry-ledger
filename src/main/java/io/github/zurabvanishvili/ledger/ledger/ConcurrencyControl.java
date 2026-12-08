package io.github.zurabvanishvili.ledger.ledger;

/**
 * How a posting protects the balance rows it reads and writes (ADR 0004).
 * Only {@link #PESSIMISTIC_ORDERED} is meant for production; the other two exist so the trade-off can be measured
 * end to end (bench/run.sh locking) and the deadlock behaviour demonstrated (LockOrderingIT).
 */
public enum ConcurrencyControl {
    /** SELECT ... FOR UPDATE of every row in one statement, ordered by (account_id, shard). Cannot deadlock. */
    PESSIMISTIC_ORDERED,
    /** SELECT ... FOR UPDATE one row at a time in request order (debit first). The naive version; deadlocks. */
    PESSIMISTIC_UNORDERED,
    /** Read without locks, write with "WHERE version = ?", retry the whole transaction on conflict. */
    OPTIMISTIC
}
