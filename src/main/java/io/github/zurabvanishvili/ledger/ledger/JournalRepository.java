package io.github.zurabvanishvili.ledger.ledger;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

@Repository
class JournalRepository {

    private final JdbcClient jdbc;

    JournalRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Instant insertTransaction(UUID id, TransactionKind kind, UUID reverses, String description) {
        return jdbc.sql("""
                        insert into journal_transactions (id, kind, reverses_id, description)
                        values (:id, :kind, :reverses, :description)
                        returning posted_at""")
                .param("id", id).param("kind", kind.name()).param("reverses", reverses)
                .param("description", description)
                .query((rs, n) -> rs.getObject(1, java.time.OffsetDateTime.class).toInstant())
                .single();
    }

    /** All legs in one round trip. */
    void insertPostings(UUID transactionId, Instant postedAt, String currency, List<PostingLeg> legs) {
        jdbc.sql("""
                        insert into postings (transaction_id, account_id, currency, amount, posted_at)
                        select :tx, l.account_id, :currency, l.amount, :postedAt
                          from unnest(:accounts, :amounts) as l(account_id, amount)""")
                .param("tx", transactionId).param("currency", currency)
                .param("postedAt", postedAt.atOffset(java.time.ZoneOffset.UTC))
                .param("accounts", new SqlArrayValue("uuid", legs.stream().map(PostingLeg::accountId).toArray()))
                .param("amounts", new SqlArrayValue("int8", legs.stream().map(PostingLeg::amount).toArray()))
                .update();
    }
}
