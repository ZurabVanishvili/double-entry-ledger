# 0001. A modular monolith (Spring Modulith), not microservices

Status: accepted

## Context

The ledger has five areas of responsibility: accounts, the journal and balances, money movement (transfers,
holds), idempotency and reconciliation. A transfer touches four of them, and its correctness rests on one property:
the idempotency key, the balance updates, the journal entry and the transfer record commit or roll back together.

## Decision

One deployable Spring Boot application, split into Spring Modulith modules (`accounts`, `ledger`, `transfers`,
`idempotency`, `reconciliation`, and an open `common` kernel), one PostgreSQL database, one local ACID transaction per
request.

- Modules talk through their public types only (`AccountCatalog`, `Ledger`, `LedgerAudit`, `HoldAudit`,
  `IdempotentExecutor`); implementation classes are package-private.
- `accounts` publishes `AccountOpened`; `ledger` reacts in the same transaction, so `accounts` does not depend on
  `ledger`.
- `ModularityTest` runs `ApplicationModules.verify()` in every build (no cycles, no reaching into internals) and
  generates the module diagram in [docs/modules](../modules).
- Write APIs of `ledger` and `idempotency` are `@Transactional(propagation = MANDATORY)`: the caller owns the
  transaction boundary and the retry policy, and cannot accidentally run a posting outside one.

## Consequences

- Atomicity across "modules" is a plain database transaction: no saga, no outbox, no compensation logic, no
  distributed failure modes (see the failure-mode table in the README).
- The modules share a database. Foreign keys cross module tables (a transfer references its journal transaction);
  that is deliberate: integrity beats schema independence for a ledger.
- Scaling is vertical for writes (one PostgreSQL primary) and horizontal for the stateless app. The measured limits
  and the capacity estimate are in [docs/capacity.md](../capacity.md). Every background job is safe to run on several
  instances (SKIP LOCKED, advisory lock, idempotent DDL).
- If one module ever needs to be split out, the module boundary and its public API already exist; the cross-module
  transaction would then have to become an explicit protocol (outbox + idempotent consumer).

## Rejected alternatives

- **Microservices (accounts, ledger, transfers as separate services).** A transfer would need a distributed
  transaction or a saga with compensations; idempotency would have to be enforced in each hop; reconciliation would
  compare data across databases with no common snapshot. All of that cost buys independent deployability, which a
  single team does not need here.
- **A monolith without enforced boundaries.** Cheaper today, but nothing stops reconciliation from writing balances
  or transfers from updating postings. Modulith's verification makes the boundaries a build failure, not a convention.
