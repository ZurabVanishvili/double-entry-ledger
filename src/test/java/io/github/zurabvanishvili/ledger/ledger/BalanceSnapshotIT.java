package io.github.zurabvanishvili.ledger.ledger;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.zurabvanishvili.ledger.support.IntegrationTest;
import io.restassured.path.json.JsonPath;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Back-dates postings over several days (directly, the API only posts "now"), builds snapshots and checks that
 * balance-as-of from snapshot + delta equals a brute-force sum over the journal at day boundaries.
 */
class BalanceSnapshotIT extends IntegrationTest {

    @Autowired
    SnapshotJob snapshotJob;

    @Autowired
    TransactionTemplate tx;

    @Test
    void balance_as_of_from_snapshots_equals_the_full_journal_sum_at_every_boundary() {
        UUID system = api.openAccount("SYSTEM", "EUR");
        UUID customer = api.openAccount("CUSTOMER", "EUR");
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        List<Instant> checkpoints = new ArrayList<>();
        for (int d = 5; d >= 2; d--) {
            Instant dayStart = today.minusDays(d).atStartOfDay(ZoneOffset.UTC).toInstant();
            Instant lastMicro = dayStart.plus(1, ChronoUnit.DAYS).minus(1, ChronoUnit.MICROS);
            postAt(system, customer, 100 * d, dayStart);       // first microsecond of the day
            postAt(system, customer, 10 * d, dayStart.plus(10, ChronoUnit.HOURS));
            postAt(system, customer, d, lastMicro);             // last microsecond of the day
            checkpoints.addAll(List.of(dayStart.minus(1, ChronoUnit.MICROS), dayStart, dayStart.plusSeconds(1),
                    dayStart.plus(12, ChronoUnit.HOURS), lastMicro.minus(1, ChronoUnit.MICROS), lastMicro));
        }
        api.transfer(system, customer, 7, "EUR").then().statusCode(201);
        checkpoints.add(Instant.now());

        jdbc.sql("update snapshot_progress set last_day = ? where id = 1").param(today.minusDays(6)).update();
        assertThat(snapshotJob.buildCompleteDays(Instant.now())).isGreaterThanOrEqualTo(4);

        for (Instant asOf : checkpoints) {
            JsonPath body = given().queryParam("asOf", asOf.toString()).get("/accounts/{id}/balance", customer)
                    .then().statusCode(200).extract().jsonPath();
            long bruteForce = jdbc.sql("select coalesce(sum(amount), 0) from postings where account_id = ? and posted_at <= ?")
                    .param(customer).param(asOf.atOffset(ZoneOffset.UTC)).query(Long.class).single();
            assertThat(body.getLong("ledgerBalance")).as("balance as of %s", asOf).isEqualTo(bruteForce);
        }
        String lastSnapshot = given().queryParam("asOf", Instant.now().toString())
                .get("/accounts/{id}/balance", customer).then().extract().path("snapshotDay");
        assertThat(lastSnapshot).isEqualTo(today.minusDays(2).toString());
    }

    @Test
    void a_day_is_not_built_until_the_grace_period_after_midnight_has_passed() {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        Instant midnight = today.atStartOfDay(ZoneOffset.UTC).toInstant();
        jdbc.sql("update snapshot_progress set last_day = ? where id = 1").param(today.minusDays(2)).update();

        assertThat(snapshotJob.buildCompleteDays(midnight.plusSeconds(60))).as("1 minute after midnight").isZero();
        assertThat(snapshotJob.buildCompleteDays(midnight.plusSeconds(301))).as("past the 5 minute grace").isOne();
    }

    private void postAt(UUID from, UUID to, long amount, Instant at) {
        tx.executeWithoutResult(s -> {
            UUID id = UUID.randomUUID();
            jdbc.sql("insert into journal_transactions (id, kind, posted_at) values (?, 'TRANSFER', ?)")
                    .param(id).param(at.atOffset(ZoneOffset.UTC)).update();
            jdbc.sql("""
                            insert into postings (transaction_id, account_id, currency, amount, posted_at)
                            values (?, ?, 'EUR', ?, ?), (?, ?, 'EUR', ?, ?)""")
                    .params(id, from, -amount, at.atOffset(ZoneOffset.UTC), id, to, amount, at.atOffset(ZoneOffset.UTC))
                    .update();
            jdbc.sql("update account_balances set balance = balance - ? where account_id = ?").params(amount, from).update();
            jdbc.sql("update account_balances set balance = balance + ? where account_id = ?").params(amount, to).update();
        });
    }
}
