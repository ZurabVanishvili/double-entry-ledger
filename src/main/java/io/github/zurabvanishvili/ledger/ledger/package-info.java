/**
 * The journal (append-only transactions and postings), materialised balances (optionally sharded), holds'
 * reservations, balance history (snapshots, as-of queries) and statements.
 */
@org.springframework.modulith.ApplicationModule(displayName = "Ledger")
package io.github.zurabvanishvili.ledger.ledger;
