package io.github.zurabvanishvili.ledger.ledger;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

@Repository
class BalanceRepository {

    private static final String COLUMNS = "b.account_id, b.shard, b.account_type, b.balance, b.reserved, b.version";

    private final JdbcClient jdbc;

    BalanceRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void open(UUID accountId, String accountType, int shards) {
        jdbc.sql("""
                        insert into account_balances (account_id, shard, account_type)
                        select :id, s, :type from generate_series(0, :shards - 1) s""")
                .param("id", accountId).param("type", accountType).param("shards", shards)
                .update();
    }

    /** Locks all rows in one statement, in the global order (account_id, shard). */
    List<BalanceRow> lockOrdered(Collection<BalanceKey> keys) {
        return selectKeys(keys, "order by b.account_id, b.shard for update of b");
    }

    /** Locks a single row. Used one key at a time by the unordered strategy. */
    BalanceRow lockOne(BalanceKey key) {
        return jdbc.sql("select " + COLUMNS + " from account_balances b where account_id = :id and shard = :shard for update")
                .param("id", key.accountId()).param("shard", key.shard())
                .query(BalanceRepository::map)
                .single();
    }

    /** Reads rows without locking (optimistic strategy). */
    List<BalanceRow> read(Collection<BalanceKey> keys) {
        return selectKeys(keys, "order by b.account_id, b.shard");
    }

    private List<BalanceRow> selectKeys(Collection<BalanceKey> keys, String suffix) {
        UUID[] ids = keys.stream().map(BalanceKey::accountId).toArray(UUID[]::new);
        Integer[] shards = keys.stream().map(BalanceKey::shard).toArray(Integer[]::new);
        return jdbc.sql("select " + COLUMNS + """
                         from account_balances b
                         join unnest(:ids, :shards) as k(account_id, shard)
                           on b.account_id = k.account_id and b.shard = k.shard
                        """ + suffix)
                .param("ids", new SqlArrayValue("uuid", (Object[]) ids))
                .param("shards", new SqlArrayValue("int4", (Object[]) shards))
                .query(BalanceRepository::map)
                .list();
    }

    /** Applies deltas to rows this transaction already holds locks on, in one statement. */
    void apply(Map<BalanceKey, Delta> deltas) {
        List<Map.Entry<BalanceKey, Delta>> entries = List.copyOf(deltas.entrySet());
        jdbc.sql("""
                        update account_balances b
                           set balance = b.balance + d.balance_delta,
                               reserved = b.reserved + d.reserved_delta,
                               version = b.version + 1
                          from unnest(:ids, :shards, :balanceDeltas, :reservedDeltas)
                               as d(account_id, shard, balance_delta, reserved_delta)
                         where b.account_id = d.account_id and b.shard = d.shard""")
                .param("ids", new SqlArrayValue("uuid", entries.stream().map(e -> e.getKey().accountId()).toArray()))
                .param("shards", new SqlArrayValue("int4", entries.stream().map(e -> e.getKey().shard()).toArray()))
                .param("balanceDeltas", new SqlArrayValue("int8", entries.stream().map(e -> e.getValue().balance()).toArray()))
                .param("reservedDeltas", new SqlArrayValue("int8", entries.stream().map(e -> e.getValue().reserved()).toArray()))
                .update();
    }

    /** Compare-and-set on the row version. Returns false when another transaction changed the row first. */
    boolean applyIfVersion(BalanceKey key, Delta delta, long expectedVersion) {
        return jdbc.sql("""
                        update account_balances
                           set balance = balance + :balanceDelta, reserved = reserved + :reservedDelta,
                               version = version + 1
                         where account_id = :id and shard = :shard and version = :version""")
                .param("balanceDelta", delta.balance()).param("reservedDelta", delta.reserved())
                .param("id", key.accountId()).param("shard", key.shard()).param("version", expectedVersion)
                .update() == 1;
    }

    Totals totals(UUID accountId) {
        return jdbc.sql("""
                        select coalesce(sum(balance), 0), coalesce(sum(balance - reserved), 0)
                          from account_balances where account_id = :id""")
                .param("id", accountId)
                .query((rs, n) -> new Totals(rs.getLong(1), rs.getLong(2)))
                .single();
    }

    record Delta(long balance, long reserved) {

        Delta plus(long balanceDelta, long reservedDelta) {
            return new Delta(balance + balanceDelta, reserved + reservedDelta);
        }
    }

    record Totals(long ledger, long available) {
    }

    private static BalanceRow map(ResultSet rs, int n) throws SQLException {
        return new BalanceRow(rs.getObject("account_id", UUID.class), rs.getInt("shard"),
                "SYSTEM".equals(rs.getString("account_type")), rs.getLong("balance"), rs.getLong("reserved"),
                rs.getLong("version"));
    }
}
