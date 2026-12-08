# 0009. Reconciliation proves derived state against the journal from one MVCC snapshot

Status: accepted

## Context

Balances are materialised for speed (funds checks, reads). Materialised state can drift: a bug in a new code path,
a manual "fix", a restore of one table but not another. The database constraints of [ADR 0002](0002-invariants-enforced-by-the-database.md)
cannot catch a balance row that is internally valid but wrong.

## Decision

A reconciliation run ([ReconciliationService](../../src/main/java/io/github/zurabvanishvili/ledger/reconciliation/ReconciliationService.java))
checks, in **one read-only REPEATABLE READ transaction**:

1. per account: sum of balance rows (all shards) == sum of postings;
2. per currency: sum of all postings == 0;
3. per account: `reserved` == sum of ACTIVE holds.

Every discrepancy is stored (`reconciliation_discrepancies`: kind, account, expected, actual), the latest count is
exported as the `ledger.reconciliation.discrepancies` gauge (red stat panel on the Grafana dashboard), and logged at
ERROR. It runs every 10 minutes (advisory lock: one instance at a time) and on demand via `POST /reconciliation/run`.

Proof: [ReconciliationIT](../../src/test/java/io/github/zurabvanishvili/ledger/reconciliation/ReconciliationIT.java)
corrupts a balance row and a reservation directly in the database and asserts that the next run reports exactly
that account with the right expected/actual values. The property test requires a CLEAN run after every random
sequence, and the crash test requires one after each kill.

## Consequences

- REPEATABLE READ gives all three checks the same snapshot while transfers keep committing, without taking a single
  lock; READ COMMITTED would compare balances and postings taken at different moments and report false
  discrepancies under load.
- A full run aggregates the whole journal; its cost on the seeded journal is measured in
  [bench/results.md](../../bench/results.md) section 4. An incremental variant (snapshots + postings since the last
  run) is the next step if that becomes too slow; it is not built.
- The long-running snapshot holds back vacuum for its duration.

## Rejected alternatives

- **Trusting the constraints alone.** They prevent invalid states, not wrong-but-valid ones.
- **Recomputing balances from postings on every read.** Removes drift by removing the materialisation, at the cost
  of an aggregate per funds check.
- **Auto-correcting discrepancies.** A discrepancy means some writer is wrong; silently overwriting the balance would
  hide the bug. Correction stays a human decision, expressed as a reversal or adjustment transaction.
