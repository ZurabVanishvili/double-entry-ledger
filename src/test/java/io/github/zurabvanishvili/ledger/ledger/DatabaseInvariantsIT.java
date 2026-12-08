package io.github.zurabvanishvili.ledger.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.zurabvanishvili.ledger.support.IntegrationTest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * The invariants hold even for code that bypasses the service layer: these tests talk to PostgreSQL over plain
 * JDBC, exactly like a buggy batch job or a manual fix in psql would.
 */
class DatabaseInvariantsIT extends IntegrationTest {

    @Autowired
    DataSource dataSource;

    @Test
    void unbalanced_transaction_inserted_directly_is_rejected_at_commit() throws SQLException {
        UUID system = api.openAccount("SYSTEM", "EUR");
        UUID customer = api.openAccount("CUSTOMER", "EUR");
        UUID tx = UUID.randomUUID();

        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            insertTransaction(c, tx);
            insertPosting(c, tx, system, "EUR", -100);
            insertPosting(c, tx, customer, "EUR", 90); // 10 cents vanish
            // the statements succeed: the check is deferred to COMMIT
            assertThatThrownBy(c::commit)
                    .isInstanceOf(SQLException.class)
                    .satisfies(e -> assertThat(((SQLException) e).getSQLState()).isEqualTo("23514"))
                    .hasMessageContaining("unbalanced");
        }
        assertThat(jdbc.sql("select count(*) from postings where transaction_id = ?").param(tx).query(Long.class).single())
                .isZero();
    }

    @Test
    void balanced_transaction_inserted_directly_commits() throws SQLException {
        UUID system = api.openAccount("SYSTEM", "EUR");
        UUID customer = api.openAccount("CUSTOMER", "EUR");
        UUID tx = UUID.randomUUID();

        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            insertTransaction(c, tx);
            insertPosting(c, tx, customer, "EUR", 100); // order of legs does not matter
            insertPosting(c, tx, system, "EUR", -100);
            applyToBalance(c, customer, 100);
            applyToBalance(c, system, -100);
            c.commit();
        }
        assertThat(jdbc.sql("select count(*) from postings where transaction_id = ?").param(tx).query(Long.class).single())
                .isEqualTo(2);
    }

    @Test
    void transaction_balanced_in_total_but_not_per_currency_is_rejected() throws SQLException {
        UUID eur = api.openAccount("SYSTEM", "EUR");
        UUID usd = api.openAccount("SYSTEM", "USD");
        UUID tx = UUID.randomUUID();

        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            insertTransaction(c, tx);
            insertPosting(c, tx, eur, "EUR", 100);
            insertPosting(c, tx, usd, "USD", -100);
            assertThatThrownBy(c::commit).isInstanceOf(SQLException.class).hasMessageContaining("unbalanced");
        }
    }

    @Test
    void posting_in_a_currency_other_than_the_accounts_is_rejected() throws SQLException {
        UUID eur = api.openAccount("SYSTEM", "EUR");
        UUID tx = UUID.randomUUID();

        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            insertTransaction(c, tx);
            assertThatThrownBy(() -> insertPosting(c, tx, eur, "USD", 100))
                    .isInstanceOf(SQLException.class)
                    .satisfies(e -> assertThat(((SQLException) e).getSQLState()).isEqualTo("23503"));
            c.rollback();
        }
    }

    @Test
    void journal_transaction_without_postings_is_rejected_at_commit() throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            insertTransaction(c, UUID.randomUUID());
            assertThatThrownBy(c::commit).isInstanceOf(SQLException.class).hasMessageContaining("has no postings");
        }
    }

    @Test
    void postings_and_journal_transactions_are_append_only() throws SQLException {
        UUID system = api.openAccount("SYSTEM", "EUR");
        UUID customer = api.openAccount("CUSTOMER", "EUR");
        UUID tx = UUID.randomUUID();
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            insertTransaction(c, tx);
            insertPosting(c, tx, system, "EUR", -100);
            insertPosting(c, tx, customer, "EUR", 100);
            applyToBalance(c, customer, 100);
            applyToBalance(c, system, -100);
            c.commit();
        }

        assertRejectedAsAppendOnly("update postings set amount = 1000 where transaction_id = '" + tx + "' and amount > 0");
        assertRejectedAsAppendOnly("delete from postings where transaction_id = '" + tx + "'");
        assertRejectedAsAppendOnly("truncate postings cascade");
        assertRejectedAsAppendOnly("update journal_transactions set description = 'edited' where id = '" + tx + "'");
        assertRejectedAsAppendOnly("delete from journal_transactions where id = '" + tx + "'");
    }

    @Test
    void customer_balance_row_cannot_go_negative_even_through_a_direct_update() throws SQLException {
        UUID customer = api.openAccount("CUSTOMER", "EUR");
        UUID system = api.openAccount("SYSTEM", "EUR");

        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            assertThatThrownBy(() -> s.executeUpdate(
                    "update account_balances set balance = -1 where account_id = '" + customer + "'"))
                    .isInstanceOf(SQLException.class)
                    .hasMessageContaining("customer_balance_not_negative");
            assertThatThrownBy(() -> s.executeUpdate(
                    "update account_balances set reserved = 1 where account_id = '" + customer + "'"))
                    .as("reserving more than the balance is the same violation")
                    .hasMessageContaining("customer_balance_not_negative");
            // system accounts are the mirror of customer money and may go negative
            assertThat(s.executeUpdate("update account_balances set balance = -1 where account_id = '" + system + "'"))
                    .isEqualTo(1);
            s.executeUpdate("update account_balances set balance = 0 where account_id = '" + system + "'");
        }
    }

    @Test
    void balance_row_cannot_claim_a_type_different_from_its_account() throws SQLException {
        UUID customer = api.openAccount("CUSTOMER", "EUR");
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            assertThatThrownBy(() -> s.executeUpdate(
                    "update account_balances set account_type = 'SYSTEM' where account_id = '" + customer + "'"))
                    .isInstanceOf(SQLException.class)
                    .satisfies(e -> assertThat(((SQLException) e).getSQLState()).isEqualTo("23503"));
        }
    }

    private void assertRejectedAsAppendOnly(String sql) throws SQLException {
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            assertThatThrownBy(() -> s.execute(sql))
                    .as(sql)
                    .isInstanceOf(SQLException.class)
                    .hasMessageContaining("append-only")
                    .satisfies(e -> assertThat(((SQLException) e).getSQLState()).isEqualTo("42501"));
        }
    }

    private static void applyToBalance(Connection c, UUID account, long amount) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "update account_balances set balance = balance + ? where account_id = ? and shard = 0")) {
            ps.setLong(1, amount);
            ps.setObject(2, account);
            ps.executeUpdate();
        }
    }

    private static void insertTransaction(Connection c, UUID tx) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "insert into journal_transactions (id, kind, posted_at) values (?, 'TRANSFER', now())")) {
            ps.setObject(1, tx);
            ps.executeUpdate();
        }
    }

    private static void insertPosting(Connection c, UUID tx, UUID account, String currency, long amount)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                insert into postings (transaction_id, account_id, currency, amount, posted_at)
                values (?, ?, ?, ?, (select posted_at from journal_transactions where id = ?))""")) {
            ps.setObject(1, tx);
            ps.setObject(2, account);
            ps.setString(3, currency);
            ps.setLong(4, amount);
            ps.setObject(5, tx);
            ps.executeUpdate();
        }
    }
}
