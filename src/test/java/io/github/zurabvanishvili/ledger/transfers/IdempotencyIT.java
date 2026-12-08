package io.github.zurabvanishvili.ledger.transfers;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

import io.github.zurabvanishvili.ledger.common.ProblemType;
import io.github.zurabvanishvili.ledger.support.IntegrationTest;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class IdempotencyIT extends IntegrationTest {

    @Test
    void missing_idempotency_key_is_rejected() {
        UUID alice = api.fundedCustomer("EUR", 1_000);
        UUID bob = api.openAccount("CUSTOMER", "EUR");
        given().contentType(ContentType.JSON)
                .body("{\"fromAccountId\":\"" + alice + "\",\"toAccountId\":\"" + bob + "\",\"amount\":1,\"currency\":\"EUR\"}")
                .post("/transfers")
                .then().statusCode(400)
                .body("type", equalTo(ProblemType.IDEMPOTENCY_KEY_MISSING.uri().toString()));
    }

    @Test
    void replay_with_the_same_body_returns_the_original_response_and_moves_money_once() {
        UUID alice = api.fundedCustomer("EUR", 1_000);
        UUID bob = api.openAccount("CUSTOMER", "EUR");
        String key = UUID.randomUUID().toString();

        Response first = api.transfer(key, alice, bob, 100, "EUR");
        Response replay = api.transfer(key, alice, bob, 100, "EUR");

        assertThat(first.statusCode()).isEqualTo(201);
        assertThat(replay.statusCode()).isEqualTo(201);
        assertThat(replay.body().asString()).isEqualTo(first.body().asString());
        assertThat(replay.header("Location")).isEqualTo(first.header("Location"));
        assertThat(first.header("Idempotent-Replayed")).isEqualTo("false");
        assertThat(replay.header("Idempotent-Replayed")).isEqualTo("true");
        assertThat(api.ledgerBalance(alice)).isEqualTo(900);
        assertThat(api.ledgerBalance(bob)).isEqualTo(100);
    }

    @Test
    void replay_recognises_the_same_request_with_different_field_order_and_whitespace() {
        UUID alice = api.fundedCustomer("EUR", 1_000);
        UUID bob = api.openAccount("CUSTOMER", "EUR");
        String key = UUID.randomUUID().toString();
        String compact = "{\"fromAccountId\":\"%s\",\"toAccountId\":\"%s\",\"amount\":100,\"currency\":\"EUR\"}"
                .formatted(alice, bob);
        String reordered = "{ \"currency\": \"EUR\",\n  \"amount\": 100, \"toAccountId\": \"%s\", \"fromAccountId\": \"%s\" }"
                .formatted(bob, alice);

        String original = given().contentType(ContentType.JSON).header("Idempotency-Key", key).body(compact)
                .post("/transfers").then().statusCode(201).extract().asString();
        given().contentType(ContentType.JSON).header("Idempotency-Key", key).body(reordered)
                .post("/transfers").then().statusCode(201).header("Idempotent-Replayed", "true")
                .body(equalTo(original));
        assertThat(api.ledgerBalance(alice)).isEqualTo(900);
    }

    @Test
    void same_key_with_a_different_body_is_a_conflict() {
        UUID alice = api.fundedCustomer("EUR", 1_000);
        UUID bob = api.openAccount("CUSTOMER", "EUR");
        String key = UUID.randomUUID().toString();

        api.transfer(key, alice, bob, 100, "EUR").then().statusCode(201);
        api.transfer(key, alice, bob, 200, "EUR").then().statusCode(409)
                .contentType("application/problem+json")
                .body("type", equalTo(ProblemType.IDEMPOTENCY_KEY_REUSED.uri().toString()))
                .body("idempotencyKey", equalTo(key));
        assertThat(api.ledgerBalance(alice)).isEqualTo(900);
    }

    @Test
    void failed_request_is_not_recorded_so_a_retry_with_the_same_key_can_succeed() {
        UUID system = api.openAccount("SYSTEM", "EUR");
        UUID alice = api.openAccount("CUSTOMER", "EUR");
        UUID bob = api.openAccount("CUSTOMER", "EUR");
        String key = UUID.randomUUID().toString();

        api.transfer(key, alice, bob, 100, "EUR").then().statusCode(422);
        api.transfer(system, alice, 100, "EUR").then().statusCode(201);
        api.transfer(key, alice, bob, 100, "EUR").then().statusCode(201).header("Idempotent-Replayed", "false");
        assertThat(api.ledgerBalance(bob)).isEqualTo(100);
    }

    @Test
    void concurrent_requests_with_the_same_key_create_exactly_one_transaction() throws Exception {
        UUID alice = api.fundedCustomer("EUR", 1_000);
        UUID bob = api.openAccount("CUSTOMER", "EUR");
        String key = UUID.randomUUID().toString();
        String body = "{\"fromAccountId\":\"%s\",\"toAccountId\":\"%s\",\"amount\":100,\"currency\":\"EUR\"}"
                .formatted(alice, bob);
        int threads = 16;
        HttpClient client = HttpClient.newHttpClient();
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<HttpResponse<String>>> futures = new ArrayList<>();

        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/transfers"))
                            .header("Content-Type", "application/json").header("Idempotency-Key", key)
                            .POST(HttpRequest.BodyPublishers.ofString(body)).build();
                    ready.countDown();
                    go.await();
                    return client.send(request, HttpResponse.BodyHandlers.ofString());
                }));
            }
            ready.await();
            go.countDown();
            List<HttpResponse<String>> responses = new ArrayList<>();
            for (Future<HttpResponse<String>> f : futures) {
                responses.add(f.get());
            }

            assertThat(responses).allSatisfy(r -> assertThat(r.statusCode()).isEqualTo(201));
            Set<String> bodies = responses.stream().map(HttpResponse::body).collect(Collectors.toSet());
            assertThat(bodies).as("every caller sees the same transfer").hasSize(1);
            assertThat(responses.stream().filter(r -> r.headers().firstValue("Idempotent-Replayed").orElse("").equals("false")))
                    .as("exactly one request did the work").hasSize(1);
        }
        assertThat(jdbc.sql("select count(*) from transfers where from_account_id = ?").param(alice).query(Long.class).single())
                .isEqualTo(1);
        assertThat(api.ledgerBalance(alice)).isEqualTo(900);
        assertThat(api.ledgerBalance(bob)).isEqualTo(100);
    }
}
