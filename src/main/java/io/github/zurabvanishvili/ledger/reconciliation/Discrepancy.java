package io.github.zurabvanishvili.ledger.reconciliation;

import java.util.UUID;

/** {@code expected} is what the journal (or the holds) say, {@code actual} what the derived state says. */
record Discrepancy(String kind, UUID accountId, String currency, long expected, long actual) {
}
