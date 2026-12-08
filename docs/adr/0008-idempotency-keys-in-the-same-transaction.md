# 0008. Idempotency keys are claimed in the same transaction as the money movement

Status: accepted

## Context

Clients retry: timeouts, lost responses, crashed load balancers. Without protection a retried `POST /transfers`
moves money twice. Two properties are needed: a replay returns the original answer, and concurrent duplicates
produce exactly one transfer.

## Decision

`Idempotency-Key` is required on `POST /transfers` and `POST /holds`
([IdempotentExecutor](../../src/main/java/io/github/zurabvanishvili/ledger/idempotency/IdempotentExecutor.java)).

1. Inside the request's database transaction, first statement:
   `INSERT INTO idempotency_keys (scope, key, request_hash) ... ON CONFLICT DO NOTHING`.
2. If the row was inserted, this transaction owns the key: do the work, store the response (status + body),
   commit everything together.
3. If not, a committed row exists: same SHA-256 of the canonical request (properties sorted, whitespace
   irrelevant) -> return the stored status and body with `Idempotent-Replayed: true`; different hash ->
   `409 idempotency-key-reused`.
4. A concurrent duplicate blocks on the primary key inside step 1 until the first transaction ends, then sees its
   committed row (replay) or, if it rolled back, inserts the key itself. No polling, no "in progress" state.
5. **Only successful outcomes are recorded.** A request that fails (insufficient funds, validation, crash) rolls
   back its key together with everything else, so a retry with the same key executes again. That is safe because
   the failed attempt applied nothing.
6. The server never retries an ambiguous commit (connection lost during COMMIT). It answers 503; the client retries
   with the same key and gets either the replay (it had committed) or a fresh execution (it had not).

Proof: [IdempotencyIT](../../src/test/java/io/github/zurabvanishvili/ledger/transfers/IdempotencyIT.java)
(16 threads released by a `CountDownLatch` with one key -> 16 identical 201 responses, exactly one transfer, one
debit), [CrashSafetyIT](../../src/test/java/io/github/zurabvanishvili/ledger/transfers/CrashSafetyIT.java), and the
docker-kill test in [bench/results.md](../../bench/results.md) section 5, where every request with an unknown outcome
is resolved through its key.

## Consequences

- Keys are retained for 24 h (`ledger.idempotency.retention`); a retry after that executes again.
- A business rejection is not cached: retrying an `insufficient-funds` request after funds arrive succeeds. Clients
  that want "same answer forever" semantics for rejections do not get them; that was judged less surprising for a
  money-moving API than replaying a stale rejection.
- One extra index insert per request, inside the transaction.

## Rejected alternatives

- **Separate "in progress" record committed before the work.** Needs a recovery path
  for records stuck in progress after a crash. Keeping the key in the work's transaction makes that state impossible.
- **Unique constraint on a client reference in the transfers table only.** Gives at-most-once, but no replay of the
  original response and no detection of a key reused with a different body.
- **Redis/cache-based keys.** A second system whose state can disagree with the database on crash.
