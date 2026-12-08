-- End-of-day balance per account and UTC day, written only for days on which the account had postings.
-- balance(asOf) = latest snapshot before asOf's day + postings since that snapshot (one or two partitions),
-- instead of summing the account's whole history.
create table balance_snapshots (
    account_id uuid   not null references accounts (id),
    day        date   not null,
    balance    bigint not null,
    primary key (account_id, day)
);

-- Days are built strictly in order; last_day is the newest complete day.
create table snapshot_progress (
    id       smallint primary key default 1 check (id = 1),
    last_day date not null
);
insert into snapshot_progress (id, last_day) values (1, (now() at time zone 'UTC')::date - 1);

create function build_balance_snapshots(p_day date) returns int
    language plpgsql as
$$
declare
    last    date;
    written int;
begin
    select last_day into last from snapshot_progress where id = 1 for update;
    if p_day <> last + 1 then
        raise exception 'snapshots are built one day at a time: last built %, requested %', last, p_day;
    end if;
    insert into balance_snapshots (account_id, day, balance)
    select d.account_id, p_day, coalesce(prev.balance, 0) + d.delta
      from (select account_id, sum(amount) as delta
              from postings
             where posted_at >= (p_day::timestamp at time zone 'UTC')
               and posted_at < ((p_day + 1)::timestamp at time zone 'UTC')
             group by account_id) d
      left join lateral (select s.balance
                           from balance_snapshots s
                          where s.account_id = d.account_id and s.day < p_day
                          order by s.day desc
                          limit 1) prev on true
    on conflict (account_id, day) do update set balance = excluded.balance;
    get diagnostics written = row_count;
    update snapshot_progress set last_day = p_day where id = 1;
    return written;
end
$$;
