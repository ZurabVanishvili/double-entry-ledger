-- Accounts are immutable after creation: type, currency and shard count never change.
create table accounts (
    id             uuid primary key,
    name           text        not null check (length(name) between 1 and 100),
    type           text        not null check (type in ('CUSTOMER', 'SYSTEM')),
    currency       char(3)     not null check (currency ~ '^[A-Z]{3}$'),
    balance_shards smallint    not null default 1 check (balance_shards between 1 and 64),
    created_at     timestamptz not null default now(),
    -- targets for composite foreign keys: postings must use the account's currency,
    -- balance rows must carry the account's type (it drives the overdraft CHECK)
    unique (id, currency),
    unique (id, type)
);
