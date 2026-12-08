-- Double-entry journal. Invariants are enforced here, not only in application code:
--   1. every journal transaction's postings sum to zero per currency (deferred constraint trigger, checked at COMMIT)
--   2. postings and journal transactions are append-only (UPDATE/DELETE/TRUNCATE rejected by triggers)
--   3. a posting's currency is its account's currency (composite foreign key)
--   4. customer balance rows can never go below zero available balance (CHECK on the balance row)

create table journal_transactions (
    id          uuid primary key,
    kind        text        not null check (kind in ('TRANSFER', 'HOLD_CAPTURE', 'REVERSAL')),
    -- a transaction can be reversed at most once; the reversal points at the original
    reverses_id uuid unique references journal_transactions (id),
    description text check (length(description) <= 200),
    posted_at   timestamptz not null default now(),
    unique (id, posted_at)
);

-- Range-partitioned by month on posted_at. Partitions are created by ensure_postings_partitions(), called from a
-- migration for the bootstrap window and by the PartitionMaintenance job for future months.
create table postings (
    id             bigint generated always as identity,
    transaction_id uuid        not null,
    account_id     uuid        not null,
    currency       char(3)     not null,
    amount         bigint      not null check (amount <> 0),
    posted_at      timestamptz not null,
    primary key (id, posted_at),
    -- all postings of a transaction carry the transaction's timestamp, so they land in the same partition
    foreign key (transaction_id, posted_at) references journal_transactions (id, posted_at),
    foreign key (account_id, currency) references accounts (id, currency)
) partition by range (posted_at);

-- statement pages (keyset on posted_at, id) and balance-as-of sums; INCLUDE allows index-only scans
create index postings_account_time_idx on postings (account_id, posted_at, id) include (amount);
create index postings_transaction_idx on postings (transaction_id);
-- cheap range index for the daily snapshot job, which scans one day at a time
create index postings_posted_at_brin on postings using brin (posted_at);

create function ensure_postings_partitions(from_month date, months int) returns int
    language plpgsql as
$$
declare
    created int := 0;
    m       date;
    name    text;
begin
    for i in 0 .. months - 1 loop
        m := (date_trunc('month', from_month) + make_interval(months => i))::date;
        name := format('postings_%s', to_char(m, 'YYYY_MM'));
        if to_regclass(name) is null then
            execute format('create table %I partition of postings for values from (%L) to (%L)', name,
                           (m::timestamp at time zone 'UTC'),
                           ((m + interval '1 month')::timestamp at time zone 'UTC'));
            created := created + 1;
        end if;
    end loop;
    return created;
end
$$;

-- bootstrap window; the application extends it on startup and daily
select ensure_postings_partitions((now() at time zone 'UTC')::date - 31, 6);

-- 1. Balanced transactions. A row-level constraint trigger deferred to COMMIT, so a transaction may insert its
--    postings in any order but cannot commit while any (transaction, currency) group is non-zero.
create function check_transaction_balanced() returns trigger
    language plpgsql as
$$
declare
    bad record;
begin
    select currency, sum(amount) as total into bad
    from postings
    where transaction_id = new.transaction_id
      and posted_at = new.posted_at
    group by currency
    having sum(amount) <> 0
    limit 1;
    if found then
        raise exception 'journal transaction % is unbalanced: % % does not sum to zero',
            new.transaction_id, bad.total, bad.currency
            using errcode = 'check_violation', constraint = 'postings_balanced';
    end if;
    return null;
end
$$;

create constraint trigger postings_balanced
    after insert on postings
    deferrable initially deferred
    for each row execute function check_transaction_balanced();

-- A journal transaction without postings is meaningless; reject it at COMMIT as well.
create function check_transaction_has_postings() returns trigger
    language plpgsql as
$$
begin
    if not exists (select 1 from postings where transaction_id = new.id and posted_at = new.posted_at) then
        raise exception 'journal transaction % has no postings', new.id
            using errcode = 'check_violation', constraint = 'journal_transaction_has_postings';
    end if;
    return null;
end
$$;

create constraint trigger journal_transaction_has_postings
    after insert on journal_transactions
    deferrable initially deferred
    for each row execute function check_transaction_has_postings();

-- 2. Append-only. Corrections are new (reversal) transactions, never edits.
create function reject_journal_mutation() returns trigger
    language plpgsql as
$$
begin
    raise exception '% is append-only: % is not allowed (post a reversal instead)', tg_table_name, tg_op
        using errcode = 'insufficient_privilege';
end
$$;

create trigger postings_append_only
    before update or delete on postings
    for each row execute function reject_journal_mutation();
create trigger postings_no_truncate
    before truncate on postings
    for each statement execute function reject_journal_mutation();
create trigger journal_transactions_append_only
    before update or delete on journal_transactions
    for each row execute function reject_journal_mutation();
create trigger journal_transactions_no_truncate
    before truncate on journal_transactions
    for each statement execute function reject_journal_mutation();

-- 4. Materialised balances. One row per account, or N shard rows for hot accounts (see ADR 0005).
--    ledger balance = sum(balance), available balance = sum(balance - reserved).
create table account_balances (
    account_id   uuid     not null,
    shard        smallint not null check (shard >= 0),
    account_type text     not null,
    balance      bigint   not null default 0,
    reserved     bigint   not null default 0 check (reserved >= 0),
    version      bigint   not null default 0,
    primary key (account_id, shard),
    -- the overdraft policy is derived from the account's type by the database, not passed in by the caller
    foreign key (account_id, account_type) references accounts (id, type),
    constraint customer_balance_not_negative check (account_type = 'SYSTEM' or balance - reserved >= 0)
) with (fillfactor = 70); -- room for HOT updates: no indexed column changes on a balance update
