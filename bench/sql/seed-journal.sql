-- Deterministic large journal for the balance-as-of benchmark (bench/run.sh asof).
-- psql variables: txns (journal transactions; postings = 2 x txns), days (history length), customers, systems.
-- No RNG state: every "random" choice is hashint8extended(i, seed) of the row number with fixed seeds (42, 7),
-- so the same parameters always produce byte-identical data.
--
-- Shape: every transaction debits one of `systems` SYSTEM funding accounts and credits either the heavy merchant
-- account (10% of transactions) or one of `customers` customer accounts. Timestamps are evenly spaced over the last
-- `days` complete UTC days.
--
-- Triggers (including the balanced-transaction check) are skipped while bulk loading
-- (session_replication_role = replica, which needs a superuser); bench/run.sh then proves the loaded data is
-- consistent by running POST /reconciliation/run, which must report CLEAN.
\set ON_ERROR_STOP on
\timing on

set session_replication_role = replica;
set synchronous_commit = off;

create temp table seed as
select :txns::bigint                                                 as txns,
       :days::int                                                    as days,
       :customers::int                                               as customers,
       :systems::int                                                 as systems,
       ((now() at time zone 'UTC')::date - :days)                    as start_day,
       (((now() at time zone 'UTC')::date - :days)::timestamp at time zone 'UTC') as start_ts,
       (:days * 86400.0 / :txns)                                     as step_seconds;

-- deterministic account ids: 5eed0001-... heavy, 5eed0002-... systems, 5eed0003-... customers
create temp table seed_accounts as
select '5eed0001-0000-0000-0000-000000000000'::uuid as id, 'seed heavy merchant' as name, 'CUSTOMER' as type
union all
select ('5eed0002-0000-0000-0000-' || lpad(to_hex(s), 12, '0'))::uuid, 'seed funding ' || s, 'SYSTEM'
from seed, generate_series(0, seed.systems - 1) s
union all
select ('5eed0003-0000-0000-0000-' || lpad(to_hex(c), 12, '0'))::uuid, 'seed customer ' || c, 'CUSTOMER'
from seed, generate_series(0, seed.customers - 1) c;

insert into accounts (id, name, type, currency, balance_shards, created_at)
select id, name, type, 'EUR', 1, (select start_ts from seed) - interval '1 day' from seed_accounts;

select ensure_postings_partitions((select start_day from seed), (select days / 28 + 3 from seed));

insert into journal_transactions (id, kind, posted_at)
select ('5eed0004-0000-0000-0000-' || lpad(to_hex(i), 12, '0'))::uuid, 'TRANSFER',
       seed.start_ts + make_interval(secs => i * seed.step_seconds)
from seed, generate_series(0, seed.txns - 1) i;

insert into postings (transaction_id, account_id, currency, amount, posted_at)
select ('5eed0004-0000-0000-0000-' || lpad(to_hex(i), 12, '0'))::uuid,
       leg.account_id, 'EUR', leg.amount, seed.start_ts + make_interval(secs => i * seed.step_seconds)
from seed,
     generate_series(0, seed.txns - 1) i,
     lateral (select 100 + abs(hashint8extended(i, 7)) % 10000 as amount,
                     abs(hashint8extended(i, 42)) as pick) r,
     lateral (values (('5eed0002-0000-0000-0000-' || lpad(to_hex(i % seed.systems), 12, '0'))::uuid, -r.amount),
                     (case when r.pick % 10 = 0 then '5eed0001-0000-0000-0000-000000000000'::uuid
                           else ('5eed0003-0000-0000-0000-' || lpad(to_hex(r.pick % seed.customers), 12, '0'))::uuid
                      end, r.amount)) as leg(account_id, amount);

-- materialised balances = sum of postings, so reconciliation can verify the load
insert into account_balances (account_id, shard, account_type, balance)
select a.id, 0, a.type, coalesce(p.total, 0)
from seed_accounts a
left join (select account_id, sum(amount) as total
           from postings
           where account_id in (select id from seed_accounts)
           group by account_id) p on p.account_id = a.id;

set session_replication_role = origin;

-- rebuild end-of-day snapshots for the whole history, one day at a time, in one transaction
update snapshot_progress set last_day = (select start_day from seed) - 1 where id = 1;
do $$
declare
    d date;
begin
    for d in select generate_series((select start_day from seed), (now() at time zone 'UTC')::date - 1, interval '1 day')::date
    loop
        perform build_balance_snapshots(d);
    end loop;
end $$;

vacuum analyze accounts;
vacuum analyze journal_transactions;
vacuum analyze postings;
vacuum analyze account_balances;
vacuum analyze balance_snapshots;

select (select count(*) from postings)                                              as postings_total,
       (select count(*) from postings where account_id = '5eed0001-0000-0000-0000-000000000000') as heavy_account_postings,
       (select count(*) from balance_snapshots)                                       as snapshot_rows,
       (select pg_size_pretty(sum(pg_total_relation_size(inhrelid))) from pg_inherits
         where inhparent = 'postings'::regclass)                                     as postings_size;
