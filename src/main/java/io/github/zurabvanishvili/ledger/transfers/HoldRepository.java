package io.github.zurabvanishvili.ledger.transfers;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class HoldRepository {

    private static final String COLUMNS = """
            id, payer_account_id, payee_account_id, amount, currency, status, captured_amount,
            capture_transaction_id, expires_at, created_at, closed_at""";

    private final JdbcClient jdbc;

    HoldRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    HoldView insert(UUID id, UUID payer, UUID payee, long amount, String currency, long ttlSeconds) {
        return jdbc.sql("""
                        insert into holds (id, payer_account_id, payee_account_id, amount, currency, status, expires_at)
                        values (:id, :payer, :payee, :amount, :currency, 'ACTIVE', now() + make_interval(secs => :ttl))
                        returning""" + " " + COLUMNS)
                .param("id", id).param("payer", payer).param("payee", payee).param("amount", amount)
                .param("currency", currency).param("ttl", ttlSeconds)
                .query(HoldRepository::map).single();
    }

    Optional<HoldView> find(UUID id) {
        return jdbc.sql("select " + COLUMNS + " from holds where id = :id").param("id", id)
                .query(HoldRepository::map).optional();
    }

    Optional<HoldView> lock(UUID id) {
        return jdbc.sql("select " + COLUMNS + " from holds where id = :id for update").param("id", id)
                .query(HoldRepository::map).optional();
    }

    boolean isExpired(UUID id) {
        return jdbc.sql("select expires_at <= now() from holds where id = :id").param("id", id)
                .query(Boolean.class).single();
    }

    /**
     * Claims one due hold. SKIP LOCKED makes concurrent sweepers (several app instances) take different holds
     * instead of queueing behind each other, and skips holds a capture or void is working on right now.
     */
    Optional<HoldView> claimNextDue(Instant cutoff) {
        return jdbc.sql("select " + COLUMNS + """
                         from holds
                        where status = 'ACTIVE' and expires_at <= :cutoff
                        order by expires_at
                        limit 1
                        for update skip locked""")
                .param("cutoff", cutoff.atOffset(ZoneOffset.UTC))
                .query(HoldRepository::map).optional();
    }

    void close(UUID id, String status, Long capturedAmount, UUID captureTransactionId) {
        jdbc.sql("""
                        update holds set status = :status, captured_amount = :captured,
                               capture_transaction_id = :tx, closed_at = now()
                         where id = :id""")
                .param("status", status).param("captured", capturedAmount).param("tx", captureTransactionId)
                .param("id", id)
                .update();
    }

    /** Sum of active hold amounts per payer: what account_balances.reserved must equal (reconciliation). */
    Map<UUID, Long> activeAmountsByPayer() {
        Map<UUID, Long> result = new java.util.HashMap<>();
        jdbc.sql("select payer_account_id, sum(amount) from holds where status = 'ACTIVE' group by payer_account_id")
                .query(rs -> {
                    result.put(rs.getObject(1, UUID.class), rs.getLong(2));
                });
        return result;
    }


    private static HoldView map(ResultSet rs, int n) throws SQLException {
        long captured = rs.getLong("captured_amount");
        Long capturedAmount = rs.wasNull() ? null : captured;
        OffsetDateTime closedAt = rs.getObject("closed_at", OffsetDateTime.class);
        return new HoldView(rs.getObject("id", UUID.class), rs.getObject("payer_account_id", UUID.class),
                rs.getObject("payee_account_id", UUID.class), rs.getLong("amount"), rs.getString("currency"),
                rs.getString("status"), capturedAmount, rs.getObject("capture_transaction_id", UUID.class),
                rs.getObject("expires_at", OffsetDateTime.class).toInstant(),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                closedAt == null ? null : closedAt.toInstant());
    }
}
