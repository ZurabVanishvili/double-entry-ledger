-- Two-phase (card-style) movements. An ACTIVE hold has reserved `amount` on the payer's balance row
-- (account_balances.reserved); capture posts up to `amount` and releases the reservation, void/expiry release it.
create table holds (
    id                     uuid primary key,
    payer_account_id       uuid        not null references accounts (id),
    payee_account_id       uuid        not null references accounts (id),
    currency               char(3)     not null,
    amount                 bigint      not null check (amount > 0),
    status                 text        not null check (status in ('ACTIVE', 'CAPTURED', 'VOIDED', 'EXPIRED')),
    captured_amount        bigint check (captured_amount > 0 and captured_amount <= amount),
    capture_transaction_id uuid unique references journal_transactions (id),
    expires_at             timestamptz not null,
    created_at             timestamptz not null default now(),
    closed_at              timestamptz,
    check (payer_account_id <> payee_account_id),
    check ((status = 'CAPTURED') = (capture_transaction_id is not null))
);
-- the expiry sweeper only ever looks at active holds, oldest deadline first
create index holds_active_expiry_idx on holds (expires_at) where status = 'ACTIVE';
create index holds_active_payer_idx on holds (payer_account_id) where status = 'ACTIVE';
