package io.github.zurabvanishvili.ledger.ledger;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class HistoryRepository {

    private final JdbcClient jdbc;

    HistoryRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Balance at {@code asOf} (inclusive) straight from the journal: scans every posting of the account. */
    long sumPostingsUpTo(UUID accountId, Instant asOf) {
        return jdbc.sql("select coalesce(sum(amount), 0) from postings where account_id = :id and posted_at <= :asOf")
                .param("id", accountId).param("asOf", utc(asOf))
                .query(Long.class).single();
    }

    /** One statement page, newest first, strictly after the keyset cursor when one is given. */
    List<StatementLine> statementPage(UUID accountId, StatementCursor after, int limit) {
        String keyset = after == null ? "" : " and (p.posted_at, p.id) < (:cursorTime, :cursorId)";
        JdbcClient.StatementSpec spec = jdbc.sql("""
                        select p.id, p.transaction_id, j.kind, p.amount, p.posted_at, j.description
                          from postings p
                          join journal_transactions j on j.id = p.transaction_id and j.posted_at = p.posted_at
                         where p.account_id = :id""" + keyset + " " + """
                         order by p.posted_at desc, p.id desc
                         limit :limit""")
                .param("id", accountId).param("limit", limit);
        if (after != null) {
            spec = spec.param("cursorTime", utc(after.postedAt())).param("cursorId", after.postingId());
        }
        return spec.query((rs, n) -> new StatementLine(rs.getLong("id"), rs.getObject("transaction_id", UUID.class),
                        TransactionKind.valueOf(rs.getString("kind")), rs.getLong("amount"),
                        rs.getObject("posted_at", OffsetDateTime.class).toInstant(), rs.getString("description")))
                .list();
    }

    static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
