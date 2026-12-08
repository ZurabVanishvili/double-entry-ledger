create table transfers (
    id                      uuid primary key,
    journal_transaction_id  uuid        not null unique references journal_transactions (id),
    from_account_id         uuid        not null references accounts (id),
    to_account_id           uuid        not null references accounts (id),
    currency                char(3)     not null,
    amount                  bigint      not null check (amount > 0),
    reference               text check (length(reference) <= 100),
    reversal_transaction_id uuid unique references journal_transactions (id),
    created_at              timestamptz not null,
    reversed_at             timestamptz,
    check (from_account_id <> to_account_id)
);
