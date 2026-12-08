package io.github.zurabvanishvili.ledger.accounts;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class AccountRepository {

    private final JdbcClient jdbc;

    AccountRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    AccountInfo insert(UUID id, String name, AccountType type, String currency, int balanceShards) {
        Instant createdAt = jdbc.sql("""
                        insert into accounts (id, name, type, currency, balance_shards)
                        values (:id, :name, :type, :currency, :shards)
                        returning created_at""")
                .param("id", id).param("name", name).param("type", type.name())
                .param("currency", currency).param("shards", balanceShards)
                .query((rs, n) -> rs.getTimestamp(1).toInstant())
                .single();
        return new AccountInfo(id, name, type, currency, balanceShards, createdAt);
    }

    Optional<AccountInfo> find(UUID id) {
        return jdbc.sql("select id, name, type, currency, balance_shards, created_at from accounts where id = :id")
                .param("id", id)
                .query(AccountRepository::map)
                .optional();
    }

    private static AccountInfo map(ResultSet rs, int n) throws SQLException {
        return new AccountInfo(rs.getObject("id", UUID.class), rs.getString("name"),
                AccountType.valueOf(rs.getString("type")), rs.getString("currency"), rs.getInt("balance_shards"),
                rs.getTimestamp("created_at").toInstant());
    }
}
