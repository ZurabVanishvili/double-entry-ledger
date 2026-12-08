package io.github.zurabvanishvili.ledger.ledger;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Read-only checks of the ledger's derived state against the journal, for reconciliation. Callers run all of them
 * in one REPEATABLE READ transaction, so every check sees the same snapshot while transfers keep committing.
 */
@Service
public class LedgerAudit {

    private final JdbcClient jdbc;

    LedgerAudit(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record BalanceMismatch(UUID accountId, String currency, long journalSum, long materialised) {
    }

    public record CurrencyImbalance(String currency, long sum) {
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public long accountCount() {
        return jdbc.sql("select count(*) from accounts").query(Long.class).single();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public List<String> currencies() {
        return jdbc.sql("select distinct currency from accounts order by 1").query(String.class).list();
    }

    /** Accounts whose balance rows (summed over shards) differ from the sum of their postings. */
    @Transactional(propagation = Propagation.MANDATORY)
    public List<BalanceMismatch> balanceMismatches() {
        return jdbc.sql("""
                        with journal as (select account_id, sum(amount) as total from postings group by account_id),
                             materialised as (select account_id, sum(balance) as total
                                                from account_balances group by account_id)
                        select a.id, a.currency, coalesce(j.total, 0) as journal, coalesce(m.total, 0) as materialised
                          from accounts a
                          left join journal j on j.account_id = a.id
                          left join materialised m on m.account_id = a.id
                         where coalesce(j.total, 0) <> coalesce(m.total, 0)""")
                .query((rs, n) -> new BalanceMismatch(rs.getObject(1, UUID.class), rs.getString(2), rs.getLong(3),
                        rs.getLong(4)))
                .list();
    }

    /** Currencies whose postings do not net to zero across the whole journal. */
    @Transactional(propagation = Propagation.MANDATORY)
    public List<CurrencyImbalance> currencyImbalances() {
        return jdbc.sql("select currency, sum(amount) from postings group by currency having sum(amount) <> 0")
                .query((rs, n) -> new CurrencyImbalance(rs.getString(1), rs.getLong(2)))
                .list();
    }

    /** Reserved amount per account, only accounts with a non-zero reservation. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Map<UUID, Long> reservedByAccount() {
        Map<UUID, Long> result = new HashMap<>();
        jdbc.sql("select account_id, sum(reserved) from account_balances group by account_id having sum(reserved) <> 0")
                .query(rs -> {
                    result.put(rs.getObject(1, UUID.class), rs.getLong(2));
                });
        return result;
    }
}
