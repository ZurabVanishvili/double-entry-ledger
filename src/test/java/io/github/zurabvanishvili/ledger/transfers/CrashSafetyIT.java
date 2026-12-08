package io.github.zurabvanishvili.ledger.transfers;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.zurabvanishvili.ledger.ledger.LedgerAssertions;
import io.github.zurabvanishvili.ledger.support.ConcurrentClient;
import io.github.zurabvanishvili.ledger.support.IntegrationTest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Failures injected inside PostgreSQL at three points of a transfer's transaction. Each time the outcome must be
 * all-or-nothing: no journal transaction, no postings, no balance change, no transfer row, no idempotency key,
 * and a client retry with the same Idempotency-Key must then apply the transfer exactly once.
 */
class CrashSafetyIT extends IntegrationTest {

    @AfterEach
    void removeFaults() {
        jdbc.sql("drop trigger if exists inject_fault on postings").update();
        jdbc.sql("drop trigger if exists inject_fault_at_commit on transfers").update();
        jdbc.sql("drop function if exists inject_fault()").update();
    }

    @Test
    void failure_between_statements_after_balances_were_updated_leaves_nothing_behind() {
        Scenario s = new Scenario();
        // fires on the postings INSERT, i.e. after the balance UPDATE and the journal_transactions INSERT succeeded
        installFault("raise exception 'injected failure while writing postings'", "postings", false, s.bob);

        HttpResponse<String> failed = s.client.post("/transfers", s.key, s.body);
        assertThat(failed.statusCode()).isEqualTo(500);
        assertThat(failed.body()).contains("internal-error").doesNotContain("injected");
        s.assertNothingApplied();

        removeFaults();
        s.assertRetryAppliesExactlyOnce();
    }

    @Test
    void failure_at_commit_rolls_back_every_statement_of_the_transaction() {
        Scenario s = new Scenario();
        // deferred to COMMIT: every statement of the transfer has already succeeded when it fires
        installFault("raise exception 'injected failure at commit'", "transfers", true, s.bob);

        assertThat(s.client.post("/transfers", s.key, s.body).statusCode()).isEqualTo(500);
        s.assertNothingApplied();

        removeFaults();
        s.assertRetryAppliesExactlyOnce();
    }

    @Test
    void connection_killed_mid_transaction_like_a_crashed_app_rolls_back_and_the_client_can_retry() throws Exception {
        Scenario s = new Scenario();
        // stall the transaction while it holds its row locks, then kill its backend as a crash would
        installFault("perform pg_sleep(30)", "postings", false, s.bob);

        CompletableFuture<HttpResponse<String>> inFlight =
                CompletableFuture.supplyAsync(() -> s.client.post("/transfers", s.key, s.body));
        Integer pid = null;
        for (int i = 0; i < 100 && pid == null; i++) {
            Thread.sleep(100);
            pid = jdbc.sql("select pid from pg_stat_activity where wait_event = 'PgSleep' limit 1")
                    .query(Integer.class).optional().orElse(null);
        }
        assertThat(pid).as("transfer stalled inside its transaction").isNotNull();
        jdbc.sql("select pg_terminate_backend(?)").param(pid).query(Boolean.class).single();

        HttpResponse<String> response = inFlight.get();
        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.body()).contains("storage-unavailable");
        s.assertNothingApplied();

        removeFaults();
        s.assertRetryAppliesExactlyOnce();
    }

    private void installFault(String action, String table, boolean atCommit, UUID poisonedAccount) {
        String column = table.equals("postings") ? "account_id" : "to_account_id";
        jdbc.sql("""
                create function inject_fault() returns trigger language plpgsql as $$
                begin
                    if new.%s = '%s' then %s; end if;
                    return null;
                end $$""".formatted(column, poisonedAccount, action)).update();
        jdbc.sql(atCommit
                ? "create constraint trigger inject_fault_at_commit after insert on transfers deferrable initially deferred for each row execute function inject_fault()"
                : "create trigger inject_fault after insert on postings for each row execute function inject_fault()")
                .update();
    }

    private class Scenario {
        final UUID alice = api.fundedCustomer("EUR", 1_000);
        final UUID bob = api.openAccount("CUSTOMER", "EUR");
        final String key = UUID.randomUUID().toString();
        final String body = "{\"fromAccountId\":\"%s\",\"toAccountId\":\"%s\",\"amount\":400,\"currency\":\"EUR\"}"
                .formatted(alice, bob);
        final ConcurrentClient client = new ConcurrentClient(port);
        final long journalBefore = count("select count(*) from journal_transactions");

        void assertNothingApplied() {
            assertThat(api.ledgerBalance(alice)).isEqualTo(1_000);
            assertThat(api.ledgerBalance(bob)).isZero();
            assertThat(count("select count(*) from postings where account_id = '" + bob + "'")).isZero();
            assertThat(count("select count(*) from transfers where to_account_id = '" + bob + "'")).isZero();
            assertThat(count("select count(*) from idempotency_keys where key = '" + key + "'")).isZero();
            assertThat(count("select count(*) from journal_transactions")).isEqualTo(journalBefore);
            LedgerAssertions.assertBalancesMatchPostings(jdbc, List.of(alice, bob));
        }

        void assertRetryAppliesExactlyOnce() {
            HttpResponse<String> retry = client.post("/transfers", key, body);
            assertThat(retry.statusCode()).isEqualTo(201);
            assertThat(retry.headers().firstValue("Idempotent-Replayed")).hasValue("false");
            assertThat(client.post("/transfers", key, body).headers().firstValue("Idempotent-Replayed")).hasValue("true");
            assertThat(api.ledgerBalance(alice)).isEqualTo(600);
            assertThat(api.ledgerBalance(bob)).isEqualTo(400);
            LedgerAssertions.assertBalancesMatchPostings(jdbc, List.of(alice, bob));
            LedgerAssertions.assertJournalNetsToZeroPerCurrency(jdbc);
        }

        private long count(String sql) {
            return jdbc.sql(sql).query(Long.class).single();
        }
    }
}
