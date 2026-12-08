# CLAUDE.md

Working rules for this repository (humans and AI assistants alike).

## Purpose
A double-entry ledger service that demonstrates system design judgement: explicit decisions with measured
trade-offs, correctness under concurrency and failure handling. Not feature count.

## Stack
- Java 21, Spring Boot 3.5.x (not 4.x), Spring Modulith 1.4.x, Maven wrapper (`./mvnw`), PostgreSQL 16, Flyway.
- Persistence is plain SQL through Spring `JdbcClient` (see docs/adr/0003). No JPA.
- Tests: JUnit 5, AssertJ, REST Assured, jqwik, Testcontainers with a real PostgreSQL 16. No H2, no persistence mocks.
- Load: Gatling (Java DSL, maven plugin) in `bench/gatling`, a small Java driver in `bench/tools`.
- Observability: Micrometer, Prometheus, Grafana (provisioned), structured JSON logs with a correlation id.
- Docker Compose project `ledger`: app 8084, Postgres 5436, Prometheus 9091, Grafana 3001.
  Never touch host port 5433 or any container outside the `ledger` compose project. Always `docker compose down -v` after smoke tests/benchmarks.
- CI: GitHub Actions runs `./mvnw verify` on ubuntu-latest with Java 21.

## Code style
- Spring Modulith modules (`accounts`, `ledger`, `transfers`, `idempotency`, `reconciliation`, `common`);
  `ModularityTest` runs `ApplicationModules.verify()`.
- Layered inside each module: controller -> service -> repository.
- Records for DTOs. Database rows never leave a module as API responses.
- Constructor injection only. Bean Validation on request DTOs.
- Errors are RFC 7807 `ProblemDetail` responses with stable `type` URIs (`common.ProblemType`, docs/problems.md).
- Money is a `long` in ISO 4217 minor units plus a currency code. Never floating point.
- Simple, production-quality code. No speculative abstractions.

## Data
- Synthetic data only. No real company, employer or bank names.
- Schema changes go through Flyway migrations in `src/main/resources/db/migration`.
- Invariants live in the database (deferred balance trigger, append-only triggers, CHECK constraints);
  application checks exist for good error messages, not for safety.

## Numbers
- Never invent numbers. Every metric in README/docs comes from a script in this repo that was actually run
  (`bench/run.sh`). If something could not be measured, write `[PLACEHOLDER: what/how to measure]`.
- Warm-up first, at least 3 runs, report median plus min/max. Record machine, Docker limits and date in
  `bench/results.md`, which is generated from `bench/out/*.json` by `node bench/report.mjs`.
- README, cover image and Upwork text take their numbers from `bench/results.md` / `bench/out/*.json`.

## Git
- Small conventional commits (feat:, fix:, test:, docs:, chore:, ci:, perf:), one logical change each.
- Fix commits explain symptom -> root cause -> fix in the body.
- Every fix ships with a regression test that fails before and passes after.
- No AI attribution trailers. No secrets; use `.env.example`.

## Before you finish
- `./mvnw verify` must pass.
