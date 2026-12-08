# Upwork portfolio entry

All numbers come from [bench/results.md](../bench/results.md). Character counts come from `node docs/media/count-chars.mjs`.

## Title

<!-- title:start -->
```text
Double-Entry Ledger: Correctness Under Concurrency, Measured
```
<!-- title:end -->

## Role

Backend engineer (sole developer)

## Description (plain text)

<!-- description:start -->
```text
Problem: A money ledger must stay exact under concurrent writes, client retries, crashes and hot accounts.
Solution: Java 21 + PostgreSQL 16 service; DB-enforced double-entry, ordered row locks, sharded hot balances, idempotency keys, holds, snapshots, reconciliation.
Results: hot account 157.2 to 1,417.9 transfers/s with 32 shards; 0 deadlocks vs 68 unordered; as-of 28.41 to 4.05 ms p50 on 10M postings; SIGKILL app/DB: 0 acknowledged transfers lost.
```
<!-- description:end -->

Character count: **454** characters including the two line breaks (limit 600). Title: 60 characters (limit 70). Both counted by `node docs/media/count-chars.mjs`.

## Skills

1. Java
2. Spring Boot
3. PostgreSQL
4. System Design
5. Performance Testing

## Content blocks (upload in this order)

1. Image (cover): `D:\Dev\Portfolio\double-entry-ledger\docs\cover.png` (1600x1200)
2. Image: `D:\Dev\Portfolio\double-entry-ledger\docs\hot-account-chart.png` (1600x900)
3. Image: `D:\Dev\Portfolio\double-entry-ledger\docs\architecture-containers.png`
4. Image: `D:\Dev\Portfolio\double-entry-ledger\docs\grafana-dashboard.png`
5. Text block:

```text
Source code, ADRs, benchmark scripts and raw results: https://github.com/ZurabVanishvili/double-entry-ledger
```
