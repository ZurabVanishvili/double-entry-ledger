# 0003. SQL-first persistence with Spring JdbcClient, not JPA

Status: accepted

## Context

The interesting part of this service is precisely the SQL: which rows are locked, in which order, with which
isolation level, in how many round trips. An ORM hides exactly those decisions behind flush order, dirty checking
and lazy loading.

## Decision

Repositories are small classes using Spring's `JdbcClient` with explicit SQL and records as results.

- Locking is visible in the code: `SELECT ... ORDER BY account_id, shard FOR UPDATE OF b` in one statement.
- Batch work is one round trip: all legs of a transfer are inserted with `INSERT ... SELECT ... FROM unnest(...)`,
  all balance deltas are applied with one `UPDATE ... FROM unnest(...)`.
- PostgreSQL features are used directly: `FOR UPDATE SKIP LOCKED`, `ON CONFLICT DO NOTHING`,
  `pg_try_advisory_xact_lock`, partition pruning, `REPEATABLE READ` read-only transactions.
- The optimistic variant uses an explicit `version` column (`UPDATE ... WHERE version = ?`), the same contract as
  JPA's `@Version`, so the comparison in [ADR 0004](0004-ordered-pessimistic-locking.md) is like for like.

## Consequences

- More SQL to write and review; mapping code is by hand (a few lines per repository).
- No entity can leak into an API response: services return records, controllers return response records.
- Every statement a transfer executes is visible in `PostingEngine`, which makes lock behaviour reviewable.

## Rejected alternatives

- **Spring Data JPA / Hibernate.** Pessimistic locks via `@Lock(PESSIMISTIC_WRITE)` lock one entity per query in
  load order, which re-introduces the unordered-locking problem; batching depends on ID generation strategy; and
  the flush at commit makes the moment of the balance UPDATE implicit.
- **Spring Data JDBC.** Simpler than JPA but aggregate-oriented; the lock and batch statements above would still be
  custom queries, so it adds a layer without removing SQL.
