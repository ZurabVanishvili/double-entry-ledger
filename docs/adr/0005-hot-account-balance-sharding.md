# 0005. Sharded balances for hot accounts

Status: accepted

## Context

With ordered row locks ([ADR 0004](0004-ordered-pessimistic-locking.md)) every transfer into the same account
waits for the previous one to commit. A marketplace or merchant settlement account that receives a large share of
all payments turns into a single serialisation point: throughput into it is bounded by one row's lock hold time
(statement round trips plus the commit's WAL flush), no matter how many app instances or connections exist.

## Decision

An account can be opened with `balanceShards = N` (1..64, immutable). It then has N balance rows
`(account_id, shard 0..N-1)`:

- **Credit** (money in): picks one shard at random and locks only that row. N concurrent credits mostly hit
  different rows.
- **Debit** (money out): locks **all** N shard rows (in the global order) and drains them in shard order; each shard
  stays non-negative, so the per-row CHECK still guarantees the total never goes negative. SYSTEM accounts (allowed
  to go negative) take the whole debit from shard 0.
- **Balance read**: `sum(balance)` over N rows. Reconciliation compares that sum with the postings.
- **Postings are per account, not per shard.** Shards are a storage detail of the materialised balance; the journal
  and statements do not change.

## Measured

<!-- measured:start -->
Copied by `node bench/report.mjs` from [bench/results.md](../../bench/results.md) ("2. Hot account: credits to one merchant account"); machine and method are listed there.

64 concurrent users; every transfer moves money from one of 1,000 payer accounts into the same merchant account. With 1 shard every transfer locks the same balance row; with N shards a credit locks one random shard row. 3 runs per setting.

| Balance shards | Transfers/s | p50 | p99 | Throughput vs 1 shard | Failed |
|---:|---:|---:|---:|---:|---:|
| 1 (unsharded) | 157.2 (151.0–160.5) | 363 ms (351–379) | 900 ms (890–944) | 1.0x | 0 |
| 8 | 812.9 (786.1–814.2) | 72 ms (71–73) | 189 ms (178–196) | 5.2x | 0 |
| 16 | 1,177.0 (961.5–1,204.7) | 51 ms (50–55) | 97 ms (95–190) | 7.5x | 0 |
| 32 | 1,417.9 (1,374.1–1,444.3) | 42 ms (41–43) | 78 ms (78–89) | 9.0x | 0 |

Trade-offs that come with sharding (see docs/adr/0005-hot-account-balance-sharding.md): a debit from a sharded account locks all of its shard rows; reading its balance sums N rows; holds cannot reserve on a sharded account.
<!-- measured:end -->

Tests: [HotAccountShardingIT](../../src/test/java/io/github/zurabvanishvili/ledger/ledger/HotAccountShardingIT.java)
(800 concurrent credits into a 16-shard account sum exactly and spread over more than 8 shards; a debit larger than
any single shard drains several and an overdraw by 1 is refused with the exact available amount).

## Consequences (the honest part)

- Debits from a hot account lock N rows and serialise with each other and with every in-flight credit on any of its
  shards; sharding helps money in, not money out. Hot accounts should be paid out in batches, not per payment.
- Reads cost N rows instead of one, and a funds check on a debit needs all N.
- Holds cannot reserve on a sharded account (reservations live on one row; see [ADR 0007](0007-holds-and-expiry-with-skip-locked.md)).
- The shard count is fixed at creation. Adding shards later would be a migration (insert zero rows); removing
  shards needs a merge. Neither is implemented.
- Random shard choice means uneven shard balances; that is harmless because only the sum is meaningful and debits
  drain across shards.

## Rejected alternatives

- **Buffering credits in an append-only "pending" table and folding them into the balance periodically.** Removes
  the hot row entirely, but the balance becomes eventually consistent and funds checks on that account must add the
  pending sum.
- **Making the hot account SYSTEM and skipping the funds check.** Removes the check, not the row lock: the UPDATE
  still serialises.
- **Fewer round trips inside the lock** (stored procedure). Shortens the lock hold time by a constant factor; worth
  doing later, but does not change the single-row ceiling the way N rows do.
