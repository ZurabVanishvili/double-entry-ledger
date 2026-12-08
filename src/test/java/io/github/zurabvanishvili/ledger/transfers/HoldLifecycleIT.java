package io.github.zurabvanishvili.ledger.transfers;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

import io.github.zurabvanishvili.ledger.common.ProblemType;
import io.github.zurabvanishvili.ledger.support.IntegrationTest;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class HoldLifecycleIT extends IntegrationTest {

    @Autowired
    HoldExpiryJob expiryJob;

    @Test
    void authorise_reduces_available_but_not_ledger_balance_and_full_capture_moves_the_money() {
        UUID payer = api.fundedCustomer("EUR", 1_000);
        UUID merchant = api.openAccount("CUSTOMER", "EUR");

        String hold = authorise(payer, merchant, 300, "EUR", null).then().statusCode(201)
                .body("status", equalTo("ACTIVE")).extract().path("id");
        assertThat(api.ledgerBalance(payer)).isEqualTo(1_000);
        assertThat(api.availableBalance(payer)).isEqualTo(700);

        given().contentType(ContentType.JSON).post("/holds/{id}/capture", hold).then().statusCode(200)
                .body("status", equalTo("CAPTURED")).body("capturedAmount", equalTo(300));
        assertThat(api.ledgerBalance(payer)).isEqualTo(700);
        assertThat(api.availableBalance(payer)).isEqualTo(700);
        assertThat(api.ledgerBalance(merchant)).isEqualTo(300);
    }

    @Test
    void partial_capture_posts_the_captured_amount_and_releases_the_rest() {
        UUID payer = api.fundedCustomer("EUR", 1_000);
        UUID merchant = api.openAccount("CUSTOMER", "EUR");
        String hold = authorise(payer, merchant, 600, "EUR", null).then().statusCode(201).extract().path("id");

        given().contentType(ContentType.JSON).body(Map.of("amount", 450)).post("/holds/{id}/capture", hold)
                .then().statusCode(200).body("capturedAmount", equalTo(450));

        assertThat(api.ledgerBalance(payer)).isEqualTo(550);
        assertThat(api.availableBalance(payer)).as("the 150 not captured is released").isEqualTo(550);
        assertThat(api.ledgerBalance(merchant)).isEqualTo(450);
        given().contentType(ContentType.JSON).post("/holds/{id}/capture", hold).then().statusCode(409)
                .body("type", equalTo(ProblemType.HOLD_NOT_ACTIVE.uri().toString()))
                .body("status", equalTo("CAPTURED"));
    }

    @Test
    void capture_above_the_held_amount_is_rejected() {
        UUID payer = api.fundedCustomer("EUR", 1_000);
        UUID merchant = api.openAccount("CUSTOMER", "EUR");
        String hold = authorise(payer, merchant, 100, "EUR", null).then().statusCode(201).extract().path("id");

        given().contentType(ContentType.JSON).body(Map.of("amount", 101)).post("/holds/{id}/capture", hold)
                .then().statusCode(422).body("type", equalTo(ProblemType.CAPTURE_EXCEEDS_HOLD.uri().toString()));
        assertThat(api.availableBalance(payer)).isEqualTo(900);
    }

    @Test
    void void_releases_the_reservation_and_ends_the_hold() {
        UUID payer = api.fundedCustomer("EUR", 1_000);
        UUID merchant = api.openAccount("CUSTOMER", "EUR");
        String hold = authorise(payer, merchant, 400, "EUR", null).then().statusCode(201).extract().path("id");

        given().post("/holds/{id}/void", hold).then().statusCode(200).body("status", equalTo("VOIDED"));
        assertThat(api.availableBalance(payer)).isEqualTo(1_000);
        given().contentType(ContentType.JSON).post("/holds/{id}/capture", hold).then().statusCode(409)
                .body("type", equalTo(ProblemType.HOLD_NOT_ACTIVE.uri().toString()));
    }

    @Test
    void reserved_funds_cannot_be_spent_by_another_hold_or_a_transfer() {
        UUID payer = api.fundedCustomer("EUR", 1_000);
        UUID merchant = api.openAccount("CUSTOMER", "EUR");
        authorise(payer, merchant, 600, "EUR", null).then().statusCode(201);

        authorise(payer, merchant, 500, "EUR", null).then().statusCode(422)
                .body("type", equalTo(ProblemType.INSUFFICIENT_FUNDS.uri().toString()))
                .body("available", equalTo(400));
        api.transfer(payer, merchant, 401, "EUR").then().statusCode(422);
        api.transfer(payer, merchant, 400, "EUR").then().statusCode(201);
    }

    @Test
    void expired_hold_cannot_be_captured_and_the_sweeper_releases_it() throws InterruptedException {
        UUID payer = api.fundedCustomer("EUR", 1_000);
        UUID merchant = api.openAccount("CUSTOMER", "EUR");
        String hold = authorise(payer, merchant, 250, "EUR", 1L).then().statusCode(201).extract().path("id");
        Thread.sleep(1_200);

        given().contentType(ContentType.JSON).post("/holds/{id}/capture", hold).then().statusCode(409)
                .body("type", equalTo(ProblemType.HOLD_EXPIRED.uri().toString()));
        assertThat(expiryJob.expireDue(Instant.now())).isGreaterThanOrEqualTo(1);

        given().get("/holds/{id}", hold).then().statusCode(200).body("status", equalTo("EXPIRED"));
        assertThat(api.availableBalance(payer)).isEqualTo(1_000);
        assertThat(api.ledgerBalance(merchant)).isZero();
    }

    @Test
    void concurrent_sweepers_expire_each_hold_exactly_once() throws Exception {
        UUID payer = api.fundedCustomer("EUR", 10_000);
        UUID merchant = api.openAccount("CUSTOMER", "EUR");
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            ids.add(authorise(payer, merchant, 100, "EUR", 1L).then().statusCode(201).extract().path("id"));
        }
        Thread.sleep(1_200);
        Instant cutoff = Instant.now();

        int total = 0;
        try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
            List<Callable<Integer>> sweepers = List.of(() -> expiryJob.expireDue(cutoff),
                    () -> expiryJob.expireDue(cutoff), () -> expiryJob.expireDue(cutoff),
                    () -> expiryJob.expireDue(cutoff));
            for (Future<Integer> f : pool.invokeAll(sweepers)) {
                total += f.get();
            }
        }

        assertThat(total).isGreaterThanOrEqualTo(20);
        for (String id : ids) {
            given().get("/holds/{id}", id).then().body("status", equalTo("EXPIRED"));
        }
        assertThat(api.availableBalance(payer)).isEqualTo(10_000);
        assertThat(jdbc.sql("select reserved from account_balances where account_id = ?").param(payer)
                .query(Long.class).single()).isZero();
    }

    @Test
    void hold_on_a_sharded_hot_payer_is_rejected() {
        UUID hot = api.openAccount("CUSTOMER", "EUR", 4);
        UUID merchant = api.openAccount("CUSTOMER", "EUR");
        authorise(hot, merchant, 1, "EUR", null).then().statusCode(422)
                .body("type", equalTo(ProblemType.HOT_ACCOUNT_HOLD_NOT_SUPPORTED.uri().toString()));
    }

    @Test
    void cross_currency_hold_is_rejected() {
        UUID payer = api.fundedCustomer("EUR", 1_000);
        UUID merchant = api.openAccount("CUSTOMER", "USD");
        authorise(payer, merchant, 1, "EUR", null).then().statusCode(422)
                .body("type", equalTo(ProblemType.CURRENCY_MISMATCH.uri().toString()));
    }

    @Test
    void authorise_is_idempotent() {
        UUID payer = api.fundedCustomer("EUR", 1_000);
        UUID merchant = api.openAccount("CUSTOMER", "EUR");
        String key = UUID.randomUUID().toString();
        String first = authorise(key, payer, merchant, 100).then().statusCode(201).extract().asString();
        authorise(key, payer, merchant, 100).then().statusCode(201).header("Idempotent-Replayed", "true")
                .body(equalTo(first));
        assertThat(api.availableBalance(payer)).isEqualTo(900);
        authorise(UUID.randomUUID().toString(), payer, merchant, 100).then().statusCode(201);
        authorise("", payer, merchant, 100).then().statusCode(400)
                .body("type", equalTo(ProblemType.IDEMPOTENCY_KEY_MISSING.uri().toString()));
    }

    private Response authorise(UUID payer, UUID payee, long amount, String currency, Long ttlSeconds) {
        Map<String, Object> body = new java.util.HashMap<>(Map.of("payerAccountId", payer.toString(),
                "payeeAccountId", payee.toString(), "amount", amount, "currency", currency));
        if (ttlSeconds != null) {
            body.put("expiresInSeconds", ttlSeconds);
        }
        return given().contentType(ContentType.JSON).header("Idempotency-Key", UUID.randomUUID().toString())
                .body(body).post("/holds");
    }

    private Response authorise(String key, UUID payer, UUID payee, long amount) {
        return given().contentType(ContentType.JSON).header("Idempotency-Key", key)
                .body(Map.of("payerAccountId", payer.toString(), "payeeAccountId", payee.toString(),
                        "amount", amount, "currency", "EUR"))
                .post("/holds");
    }
}
