# 0002. Ledger invariants are enforced by PostgreSQL, not only by application code

Status: accepted

## Context

A ledger is only as trustworthy as its weakest writer. Application checks protect the API, but data is also written
by migrations, one-off scripts, a future batch job or an engineer fixing something in `psql` at 2 a.m. Each of
those can break double entry without going through the service.

## Decision

The database enforces the invariants itself ([V2__journal_and_balances.sql](../../src/main/resources/db/migration/V2__journal_and_balances.sql)):

| Invariant | Mechanism |
|---|---|
| Postings of a journal transaction sum to zero **per currency** | Row-level `CONSTRAINT TRIGGER ... DEFERRABLE INITIALLY DEFERRED` on `postings`; checked at `COMMIT`, so legs can be inserted in any order |
| A journal transaction has at least one posting | Deferred constraint trigger on `journal_transactions` |
| Postings and journal transactions are append-only | `BEFORE UPDATE OR DELETE` row triggers and `BEFORE TRUNCATE` statement triggers raise `insufficient_privilege`; corrections are reversal transactions (`reverses_id`, unique, so at most one reversal) |
| A posting is in its account's currency | Composite foreign key `(account_id, currency) -> accounts (id, currency)` |
| Customer accounts never go below zero available balance | `CHECK (account_type = 'SYSTEM' OR balance - reserved >= 0)` on every balance row; the type comes from a composite foreign key to `accounts (id, type)`, so a caller cannot claim a different type |
| All postings of a transaction share its timestamp | Composite foreign key `(transaction_id, posted_at) -> journal_transactions (id, posted_at)`; it also keeps a transaction inside one partition |

Application code still checks funds and currencies first, to return precise ProblemDetails
(`insufficient-funds`, `currency-mismatch`) instead of constraint violations.

Proof: [DatabaseInvariantsIT](../../src/test/java/io/github/zurabvanishvili/ledger/ledger/DatabaseInvariantsIT.java)
talks to PostgreSQL over plain JDBC and shows that an unbalanced transaction (and one balanced in total but not per
currency) is rejected at commit, that UPDATE/DELETE/TRUNCATE on postings and journal transactions are rejected, that
a direct UPDATE cannot make a customer balance negative, and that a balance row cannot claim another account type.

## Consequences

- Two extra index lookups per posting at commit (the deferred check). It is included in every throughput number in
  [bench/results.md](../../bench/results.md); the check filters on `(transaction_id, posted_at)` so it prunes to one
  partition.
- Bulk loads that bypass triggers (`session_replication_role = replica`, superuser only) must be verified
  afterwards; the benchmark seeder does exactly that with a reconciliation run.
- Append-only is enforced by triggers, which a table owner could drop. In production the application role would
  additionally get only `INSERT, SELECT` on journal tables (not done in this demo, where the app owns the schema).

## Rejected alternatives

- **Application-only validation.** Correct for the API, silent for every other writer.
- **A statement-level trigger with transition tables.** Cannot be deferred, so a transaction that inserts its legs
  in separate statements would fail on the first leg.
- **Storing only balances (no journal) or computing balances only from the journal.** The first loses the audit
  trail; the second makes every funds check an aggregate over history. Both are kept, and reconciliation
  ([ADR 0009](0009-reconciliation.md)) proves they agree.
