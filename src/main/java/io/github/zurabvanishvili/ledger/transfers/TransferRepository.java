package io.github.zurabvanishvili.ledger.transfers;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class TransferRepository {

    private static final String COLUMNS = """
            id, journal_transaction_id, from_account_id, to_account_id, amount, currency, reference,
            reversal_transaction_id, created_at, reversed_at""";

    private final JdbcClient jdbc;

    TransferRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void insert(TransferView t) {
        jdbc.sql("""
                        insert into transfers (id, journal_transaction_id, from_account_id, to_account_id, currency,
                                               amount, reference, created_at)
                        values (:id, :tx, :from, :to, :currency, :amount, :reference, :createdAt)""")
                .param("id", t.id()).param("tx", t.journalTransactionId())
                .param("from", t.fromAccountId()).param("to", t.toAccountId())
                .param("currency", t.currency()).param("amount", t.amount()).param("reference", t.reference())
                .param("createdAt", t.createdAt().atOffset(ZoneOffset.UTC))
                .update();
    }

    Optional<TransferView> find(UUID id) {
        return jdbc.sql("select " + COLUMNS + " from transfers where id = :id").param("id", id)
                .query(TransferRepository::map).optional();
    }

    Optional<TransferView> lock(UUID id) {
        return jdbc.sql("select " + COLUMNS + " from transfers where id = :id for update").param("id", id)
                .query(TransferRepository::map).optional();
    }

    void markReversed(UUID id, UUID reversalTransactionId, Instant reversedAt) {
        jdbc.sql("update transfers set reversal_transaction_id = :tx, reversed_at = :at where id = :id")
                .param("tx", reversalTransactionId).param("at", reversedAt.atOffset(ZoneOffset.UTC)).param("id", id)
                .update();
    }

    private static TransferView map(ResultSet rs, int n) throws SQLException {
        UUID reversal = rs.getObject("reversal_transaction_id", UUID.class);
        OffsetDateTime reversedAt = rs.getObject("reversed_at", OffsetDateTime.class);
        return new TransferView(rs.getObject("id", UUID.class), rs.getObject("journal_transaction_id", UUID.class),
                rs.getObject("from_account_id", UUID.class), rs.getObject("to_account_id", UUID.class),
                rs.getLong("amount"), rs.getString("currency"), rs.getString("reference"),
                reversal == null ? "POSTED" : "REVERSED", reversal,
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                reversedAt == null ? null : reversedAt.toInstant());
    }
}
