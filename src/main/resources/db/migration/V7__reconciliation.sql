create table reconciliation_runs (
    id                 uuid primary key,
    started_at         timestamptz not null,
    finished_at        timestamptz not null,
    accounts_checked   bigint      not null,
    currencies_checked int         not null,
    discrepancy_count  int         not null,
    status             text        not null check (status in ('CLEAN', 'DISCREPANCIES'))
);
create index reconciliation_runs_started_idx on reconciliation_runs (started_at desc);

create table reconciliation_discrepancies (
    id         bigint generated always as identity primary key,
    run_id     uuid   not null references reconciliation_runs (id),
    kind       text   not null check (kind in ('BALANCE_MISMATCH', 'CURRENCY_NOT_ZERO', 'RESERVED_MISMATCH')),
    account_id uuid,
    currency   char(3),
    expected   bigint not null,
    actual     bigint not null
);
create index reconciliation_discrepancies_run_idx on reconciliation_discrepancies (run_id);
