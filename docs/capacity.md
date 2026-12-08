# Capacity estimate

> **This is an estimate, not a measurement.** It extrapolates from the numbers in [bench/results.md](../bench/results.md),
> which were measured on one developer laptop. The load generator, the app and PostgreSQL all ran on it at the same
> time, with Docker limits of 4 CPUs for the app and 6 CPUs for PostgreSQL. Every derived number below shows its
> arithmetic, so it can be redone when the inputs change. Anything that was not measured is marked as a placeholder.

## Measured inputs (copied from bench/results.md, medians)

| Input | Value | Source |
|---|---|---|
| Uniform transfers, 64 concurrent users, 1,000 accounts | 1,313.2 transfers/s, p99 101 ms | results.md §1 |
| One hot account, 1 balance row | 157.2 transfers/s, p99 900 ms | results.md §2 |
| One hot account, 32 balance shards | 1,417.9 transfers/s, p99 78 ms | results.md §2 |
| Contention among 10 accounts, ordered locks | 361.3 transfers/s, 0 deadlocks | results.md §3 |
| Postings table size, 10,000,000 postings including indexes | 2304 MB | results.md §4 |
| Balance as-of, account with 499,938 postings, with snapshots | p50 4.05 ms, p99 9.61 ms | results.md §4 |
| Reconciliation of 10,000,000 postings / 10,101 accounts | 2 s (1 s resolution) | results.md §4 |

## Derived estimates

**Throughput of one stack (app + one PostgreSQL primary).** About 1,300 transfers/s sustained when accounts do not
collide, with p99 around 100 ms. At a peak-to-average ratio of 10:1 (assumed, not measured) that peak supports an
average of about 130 transfers/s, which is 1,313.2 / 10 × 86,400 ≈ **11.3 million transfers per day**.

**Ceiling of a single hot account.** With one balance row every transfer into the account is serialised, and the
measured 157.2 transfers/s implies a lock hold time of about 1 / 157.2 ≈ **6.4 ms** per transfer (statement round
trips plus the commit). Any account expected to receive more than roughly 100 credits/s at peak should be opened
with balance shards. With 32 shards the hot account reached the same throughput as the uniform workload
(1,417.9 vs 1,313.2 transfers/s), so in this setup the bottleneck moves from the row lock to the rest of the system.

**Storage growth.** 2304 MB / 10,000,000 postings ≈ **242 bytes per posting** including indexes, and a transfer writes
2 postings. At 1 million transfers per day the postings alone grow by about 2,000,000 × 242 B ≈ **0.48 GB per day**,
or about **176 GB per year**. Not included: `journal_transactions`, `transfers` and `idempotency_keys` (pruned after
24 h), WAL and backups. [PLACEHOLDER: measure bytes per transfer across all tables with `pg_total_relation_size`
after a fixed-size Gatling run.]

**History queries stay flat.** With daily snapshots a balance as-of query reads one snapshot row plus at most one
day of postings, so its cost depends on the activity in one day rather than on the length of history. Measured:
4.05 ms p50 for an account with 499,938 postings against 28.41 ms without snapshots. Monthly partitions let old
months be detached and archived without rewriting the table.

**Reconciliation.** 10 million postings were reconciled in about 2 s. At the 1-million-transfers-per-day volume above
that is about 5 days of postings, so a full run every 10 minutes (the default) stays cheap for a long time. Once
the journal reaches billions of rows the run should become incremental (from the last snapshot day), which is not
implemented.

## How the system scales past one stack

1. **More app instances.** The app is stateless: the holds sweeper uses `SKIP LOCKED`, the snapshot builder
   serialises on its progress row, and the scheduled reconciliation takes an advisory lock. PostgreSQL connections are the limit: 20 per instance by default.
   [PLACEHOLDER: measure throughput with 2 and 4 app instances behind a load balancer against the same database.]
2. **A bigger PostgreSQL primary.** Each transfer commits once, so the commit (WAL flush) latency and the row locks
   set the ceiling. [PLACEHOLDER: repeat bench/run.sh throughput on dedicated hardware with the load generator on a
   separate machine.]
3. **Read replicas** for statements and as-of queries. These are read-only and can tolerate replica lag if the API
   documents it.
4. **Partitioning the ledger by account range** across several primaries is the step after that. A transfer
   between partitions then needs a saga or two-phase commit, which gives up the single local transaction that this
   design relies on ([ADR 0001](adr/0001-modular-monolith.md)). It should be put off for as long as steps 1–3 are
   enough.
