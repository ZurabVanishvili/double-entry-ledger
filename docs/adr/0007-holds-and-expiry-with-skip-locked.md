# 0007. Holds reserve on the balance row; expiry uses FOR UPDATE SKIP LOCKED, not a distributed lock

Status: accepted

## Context

Card-style payments are two-phase: authorise (funds are no longer spendable) then capture (money moves), or void,
or the authorisation expires. Two balances matter: the ledger balance (what the journal says) and the available
balance (what may still be spent).

## Decision

- **Reservation lives on the payer's balance row** (`account_balances.reserved`). Available = `balance - reserved`.
  The same `CHECK (balance - reserved >= 0)` that protects transfers protects holds, so an authorisation can never
  over-reserve and a transfer can never spend reserved money, even when both race.
- **Capture is one journal transaction** that posts the captured amount and releases the whole reservation
  (`JournalEntry.release`). The posting engine adds the release to the set of rows it locks, so a capture still
  locks every row once, in the global order of [ADR 0004](0004-ordered-pessimistic-locking.md). Partial capture
  posts less and releases the remainder; a hold is captured at most once.
- **Lock order is always hold row first, balance rows second** (authorise inserts a new hold row, so it never waits
  on one). Transfers never lock hold rows. There is no cycle.
- **Expiry**: a scheduled sweeper claims one due hold per short transaction with
  `SELECT ... WHERE status = 'ACTIVE' AND expires_at <= :cutoff ORDER BY expires_at LIMIT 1 FOR UPDATE SKIP LOCKED`,
  releases the reservation and marks it EXPIRED. Any number of app instances can run it concurrently.
- A capture after `expires_at` is refused (`409 hold-expired`) even if the sweeper has not reached the hold yet.
- Holds cannot reserve on a sharded (hot) account (`422 hot-account-hold-not-supported`): the reservation would have
  to be split across shards. Hot accounts are collection accounts; they receive captures, which is supported.

Proof: [HoldLifecycleIT](../../src/test/java/io/github/zurabvanishvili/ledger/transfers/HoldLifecycleIT.java)
(full and partial capture, void, expiry, reserved funds unspendable, four concurrent sweepers expiring each hold
exactly once) and the property test, which interleaves holds with transfers and reversals.

## Consequences

- One transaction per expired hold costs throughput for the sweeper, but each transaction locks exactly one hold
  row and one balance row. A batched sweeper locking many holds would lock their balance rows in hold order and
  could deadlock with another sweeper or a capture; one-at-a-time avoids that without extra sorting logic.
- Expiry is as timely as the sweep interval (10 s by default), but correctness does not depend on it: capture checks
  the deadline itself.
- Holds are not historical: `balance?asOf=` returns the ledger balance only.

## Rejected alternatives

- **ShedLock (or another leader election) around the sweeper.** Adds a lock table and a lease duration to tune,
  and still serialises all expiry on one instance. SKIP LOCKED gives mutual exclusion per hold, which is what
  correctness needs, and lets instances share the work.
- **Holds as journal postings to a "pending" account.** Doubles the journal volume and mixes reservations into the
  audited ledger balance; available balance would need a second materialisation anyway.
- **Computing available balance as `balance - sum(active holds)` at read time.** The funds check would need an
  aggregate over holds inside every transfer, and the database could not enforce `available >= 0` with a CHECK.
