package io.github.zurabvanishvili.ledger.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Collection;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;

/** Invariant checks straight against the tables, independent of the code under test. */
public final class LedgerAssertions {

    private LedgerAssertions() {
    }

    /** Materialised balance (sum over shards) equals the sum of postings, for each given account. */
    public static void assertBalancesMatchPostings(JdbcClient jdbc, Collection<UUID> accounts) {
        var mismatches = jdbc.sql("""
                        select a.id, coalesce(b.total, 0) as materialised, coalesce(p.total, 0) as journal
                          from unnest(:ids) as a(id)
                          left join (select account_id, sum(balance) total from account_balances group by account_id) b
                                 on b.account_id = a.id
                          left join (select account_id, sum(amount) total from postings where account_id = any(:ids)
                                     group by account_id) p on p.account_id = a.id
                         where coalesce(b.total, 0) <> coalesce(p.total, 0)""")
                .param("ids", new SqlArrayValue("uuid", accounts.toArray()))
                .query().listOfRows();
        assertThat(mismatches).as("accounts whose balance rows disagree with their postings").isEmpty();
    }

    /** Every currency nets to zero across the whole journal. */
    public static void assertJournalNetsToZeroPerCurrency(JdbcClient jdbc) {
        var nonZero = jdbc.sql("select currency, sum(amount) from postings group by currency having sum(amount) <> 0")
                .query().listOfRows();
        assertThat(nonZero).as("currencies whose postings do not net to zero").isEmpty();
    }

    public static void assertNoNegativeCustomerBalance(JdbcClient jdbc) {
        long negative = jdbc.sql("""
                        select count(*) from account_balances
                         where account_type = 'CUSTOMER' and (balance < 0 or balance - reserved < 0)""")
                .query(Long.class).single();
        assertThat(negative).as("customer balance rows below zero").isZero();
    }
}
