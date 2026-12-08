-- A key is claimed by the INSERT at the start of the request's transaction and completed (response stored) before
-- COMMIT, so other sessions only ever see completed keys. A concurrent duplicate blocks on the primary key until
-- the first transaction ends, then either replays its stored response or, if it rolled back, proceeds itself.
create table idempotency_keys (
    scope           text        not null,
    key             text        not null,
    request_hash    char(64)    not null,
    response_status int,
    response_body   text,
    created_at      timestamptz not null default now(),
    primary key (scope, key)
);
create index idempotency_keys_created_at_idx on idempotency_keys (created_at);
