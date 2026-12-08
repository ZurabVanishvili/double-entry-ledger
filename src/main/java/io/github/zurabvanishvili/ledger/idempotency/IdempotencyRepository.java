package io.github.zurabvanishvili.ledger.idempotency;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class IdempotencyRepository {

    private final JdbcClient jdbc;

    IdempotencyRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** True if this transaction now owns the key. Blocks while another open transaction holds the same key. */
    boolean claim(String scope, String key, String requestHash) {
        return jdbc.sql("""
                        insert into idempotency_keys (scope, key, request_hash) values (:scope, :key, :hash)
                        on conflict (scope, key) do nothing""")
                .param("scope", scope).param("key", key).param("hash", requestHash)
                .update() == 1;
    }

    Optional<Existing> find(String scope, String key) {
        return jdbc.sql("""
                        select request_hash, response_status, response_body
                          from idempotency_keys where scope = :scope and key = :key""")
                .param("scope", scope).param("key", key)
                .query((rs, n) -> new Existing(rs.getString(1), rs.getInt(2), rs.getString(3)))
                .optional();
    }

    void complete(String scope, String key, int status, String body) {
        jdbc.sql("update idempotency_keys set response_status = :status, response_body = :body where scope = :scope and key = :key")
                .param("status", status).param("body", body).param("scope", scope).param("key", key)
                .update();
    }

    int deleteOlderThan(Instant cutoff) {
        return jdbc.sql("delete from idempotency_keys where created_at < :cutoff")
                .param("cutoff", cutoff.atOffset(ZoneOffset.UTC))
                .update();
    }

    record Existing(String requestHash, int status, String body) {
    }
}
