# 0004. Pessimistic row locks taken in one global order (not request order, not optimistic)

Status: accepted

## Context

A transfer reads two balances, checks funds and writes both. Under READ COMMITTED, two concurrent transfers that
read the same balance and both write would lose an update, or overdraw (the CHECK would catch the overdraw, but only
as an error). The rows must be protected for the duration of the transaction. The question is how.

## Decision

Every posting locks all balance rows it touches with **one** statement, in the global order `(account_id, shard)`:

```sql
SELECT ... FROM account_balances b JOIN unnest(:ids, :shards) k ON ...
ORDER BY b.account_id, b.shard
FOR UPDATE OF b
```

PostgreSQL locks rows as they leave the sort, so every transaction acquires its locks in the same order and a wait
cycle (deadlock) cannot form. Java-side sorting, used for the optimistic writes, compares UUIDs by their lower-case
text, which matches PostgreSQL's unsigned byte order (`UUID.compareTo` would not).

All three strategies are implemented behind `ledger.concurrency-control` so the trade-off is measured end to end
rather than argued; only `PESSIMISTIC_ORDERED` is meant for production, the others log a warning at startup.

| Strategy | Mechanism |
|---|---|
| `PESSIMISTIC_ORDERED` (default) | one `SELECT ... ORDER BY account_id, shard FOR UPDATE` |
| `PESSIMISTIC_UNORDERED` | `SELECT ... FOR UPDATE` per row in request order (debit leg first): the naive version |
| `OPTIMISTIC` | read without locks, `UPDATE ... WHERE version = ?` per row in global order; a lost race throws and the whole transaction is retried |

Every strategy runs inside `RetryingTransactions`, which retries the **whole** transaction (never one statement) on
SQLSTATE 40P01 (deadlock), 40001 (serialization failure) and optimistic conflicts, up to 5 attempts with jittered
backoff, then answers `503 concurrency-conflict` with `Retry-After`.

## Measured

<!-- measured:start -->
Copied by `node bench/report.mjs` from [bench/results.md](../../bench/results.md) ("3. Locking strategy under contention"); machine and method are listed there.

64 concurrent users, random transfers in both directions among only 10 accounts (so most transfers contend). The app is restarted with `LEDGER_CONCURRENCY_CONTROL` set to each strategy; retries: whole transaction, up to 5 attempts. PostgreSQL's deadlock_timeout is the default 1 s. 3 runs per strategy.

| Strategy | Transfers/s | Requests committed | p50 | p99 | Deadlocks (40P01) | Retries | 503: retries exhausted | 503: no DB connection in time | Other failures |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| Pessimistic, ordered (default) | 361.3 (360.6–365.3) | 100% (100–100) | 143 ms (140–144) | 725 ms (722–750) | 0 (0–0) | 0 (0–0) | 0 (0–0) | 0 (0–0) | 0 (0–0) |
| Pessimistic, request order | 3.2 (2.9–5.8) | 43% (40–71) | 4,182 ms (4,105–6,581) | 30,273 ms (23,381–37,822) | 68 (68–110) | 68 (67–109) | 1 (0–1) | 183 (106–186) | 0 (0–0) |
| Optimistic (version + retry) | 297.6 (296.0–299.7) | 57% (57–57) | 71 ms (71–71) | 209 ms (209–217) | 0 (0–0) | 41,292 (41,241–41,544) | 6,760 (6,743–6,762) | 0 (0–0) | 0 (0–0) |

503 responses are split with the `ledger.tx.retry.exhausted` counter: each exhausted retry loop is one `503 concurrency-conflict`; the remaining 503s are `503 storage-unavailable`, returned when a request waited longer than the 5 s Hikari connection timeout because the pool (20 connections) was held by transactions stuck in lock waits. Throughput counts only committed transfers, and p50/p99 are of committed transfers only: the optimistic row looks fast because the requests that lost every retry are not in its latency.
<!-- measured:end -->

Tests: [OrderedLockingIT](../../src/test/java/io/github/zurabvanishvili/ledger/ledger/OrderedLockingIT.java) (400
opposite-direction transfers on one pair, 32 threads: 0 deadlocks; 1,000 transfers over overlapping pairs:
money conserved), [UnorderedLockingIT](../../src/test/java/io/github/zurabvanishvili/ledger/ledger/UnorderedLockingIT.java)
(deadlocks observed, money still conserved thanks to the retry),
[OptimisticLockingIT](../../src/test/java/io/github/zurabvanishvili/ledger/ledger/OptimisticLockingIT.java).

## Consequences

- Contention on the same rows serialises transfers (that is the point); the cost is waiting, not aborting.
  The lock-acquisition time is exported as `ledger.lock.wait`.
- A single very hot row caps throughput at roughly 1 / (lock hold time); [ADR 0005](0005-hot-account-balance-sharding.md)
  addresses that case.
- Lock order must be respected by every future code path that locks balance rows; it is centralised in
  `PostingEngine.acquire`, and holds always lock the hold row before balance rows ([ADR 0007](0007-holds-and-expiry-with-skip-locked.md)).

## Rejected alternatives

- **Request-order locking.** Two opposite transfers on the same pair deadlock; PostgreSQL only detects it after
  `deadlock_timeout` (1 s by default), aborts one, and the retry hides it from the client at a large latency cost. In the benchmark above the
  transactions waiting on locks also held the connection pool, so most requests failed with 503 instead.
- **Optimistic versioning.** No lock waits, but every lost race re-executes the whole transaction; under contention
  the work done grows with the retry count and some requests exhaust their retries.
- **SERIALIZABLE isolation.** Correct without explicit locks, but conflicts surface as 40001 aborts at commit with
  the same retry economics as optimistic locking, plus predicate-lock overhead.
- **A single-writer queue per account.** Removes locking but adds an asynchronous hop and makes the API
  eventually consistent; overkill until one PostgreSQL primary is the limit.
