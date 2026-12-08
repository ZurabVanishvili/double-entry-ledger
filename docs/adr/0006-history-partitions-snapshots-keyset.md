# 0006. History at scale: monthly partitions, daily balance snapshots, keyset statements

Status: accepted

## Context

The journal only grows. Three read patterns must stay fast as it does: the balance at a past instant
(`GET /accounts/{id}/balance?asOf=`), an account statement paged from newest to oldest, and the daily jobs
(snapshots, reconciliation). Busy accounts accumulate hundreds of thousands of postings.

## Decision

1. **`postings` is range-partitioned by month** on `posted_at` (Flyway creates the parent and the
   `ensure_postings_partitions()` function; `PartitionMaintenance` creates partitions three months ahead on startup
   and daily). There is **no DEFAULT partition**: a missing partition makes the INSERT fail and the transfer roll back
   (tested in [PartitionMaintenanceIT](../../src/test/java/io/github/zurabvanishvili/ledger/ledger/PartitionMaintenanceIT.java)),
   instead of rows piling into a default partition that later blocks creating the real one. Old partitions can be
   detached and archived without DELETE (which the append-only trigger forbids anyway).
2. **Daily end-of-day snapshots** (`balance_snapshots(account_id, day, balance)`), written only for accounts with
   postings that day, built strictly day by day by `build_balance_snapshots(day)`.
   `balance(asOf) = latest snapshot before asOf's day + postings since then`; partition pruning limits the delta
   query to one or two partitions. Snapshot and delta are read in one REPEATABLE READ transaction.
3. **A day is built only after a grace period** (5 min) past midnight UTC. `posted_at` is the transaction start time,
   so a transaction that started at 23:59:59.9 may commit after midnight. The grace period must exceed the longest
   possible transaction, which is bounded by `statement_timeout` and `idle_in_transaction_session_timeout` (60 s each,
   set on every pooled connection). Tested in [BalanceSnapshotIT](../../src/test/java/io/github/zurabvanishvili/ledger/ledger/BalanceSnapshotIT.java),
   which also checks first/last-microsecond boundaries against a brute-force sum.
4. **Statements use keyset pagination** on `(posted_at, id)` with an opaque cursor, served by the index
   `(account_id, posted_at, id) INCLUDE (amount)`. Page N costs the same as page 1, and concurrent inserts do not
   shift or duplicate lines across pages.

## Measured

<!-- measured:start -->
Copied by `node bench/report.mjs` from [bench/results.md](../../bench/results.md) ("4. Balance as-of on a large journal"); machine and method are listed there.

Dataset (bench/sql/seed-journal.sql, deterministic, hash-seeded): 10,000,000 postings (5,000,000 journal transactions) over 730 days in monthly partitions (2304MB including indexes); 10,000 customer accounts, 100 system accounts and one heavy merchant account with 499,938 postings (typical customer account: 500 postings); 3,330,607 snapshot rows. Seeding took 474 s.

After seeding, `POST /reconciliation/run` over the whole journal returned **CLEAN** for 10,101 accounts in 2 s (wall time of the HTTP call, 1 s resolution).

Latency of `GET /accounts/{id}/balance?asOf=...` with a random instant in the seeded window, one request at a time from a client inside the compose network (500 warm-up requests, then 3 runs of 300). "Without snapshots" is the same code after `TRUNCATE balance_snapshots`, so every query sums the account's postings up to asOf.

| Account | Snapshots | p50 | p95 | p99 |
|---|---|---:|---:|---:|
| heavy (499,938 postings) | with | 4.05 ms (4.01–5.85) | 7.31 ms (7.14–10.11) | 9.61 ms (9.21–12.78) |
| heavy (499,938 postings) | without | 28.41 ms (27.66–32.59) | 52.32 ms (51.60–53.19) | 63.32 ms (58.57–64.53) |
| typical (~500 postings) | with | 4.41 ms (4.16–4.56) | 7.66 ms (6.27–7.67) | 10.49 ms (8.94–11.61) |
| typical (~500 postings) | without | 4.07 ms (3.67–5.16) | 8.85 ms (8.33–11.40) | 10.51 ms (10.51–16.15) |
<!-- measured:end -->

## Consequences

- Snapshots are derived data: they can be truncated and rebuilt at any time from the journal (the benchmark does
  exactly that to measure the "without" case).
- Back-dated postings would invalidate snapshots; the API never back-dates (posted_at is the database clock), so
  past days are immutable once built.
- Partition maintenance is a production dependency: if the job stops for more than three months, transfers fail.
  That is a loud, safe failure; it should be alerted on.
- The PRIMARY KEY must include the partition key, so posting ids are unique per partition by construction
  (identity column) rather than by a global constraint.

## Rejected alternatives

- **Running balance stored on every posting.** Makes as-of a single index lookup, but every posting must read the
  previous one under the account's lock, and any correction rewrites history.
- **OFFSET pagination.** Cost grows linearly with the page number and pages shift under concurrent inserts.
- **Time-series extension (TimescaleDB).** Solves partitioning, adds an extension dependency for something native
  partitioning already covers at this scale.
