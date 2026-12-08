package io.github.zurabvanishvili.ledger.support;

import static io.restassured.RestAssured.given;

import io.restassured.http.ContentType;
import io.restassured.response.Response;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Thin REST Assured helpers so scenario tests read like the scenario. */
public class Api {

    public UUID openAccount(String type, String currency) {
        return openAccount(type, currency, 1);
    }

    public UUID openAccount(String type, String currency, int shards) {
        return UUID.fromString(given().contentType(ContentType.JSON)
                .body(Map.of("name", type.toLowerCase() + "-" + currency, "type", type, "currency", currency,
                        "balanceShards", shards))
                .post("/accounts")
                .then().statusCode(201)
                .extract().path("id"));
    }

    public Response transfer(UUID from, UUID to, long amount, String currency) {
        return transfer(UUID.randomUUID().toString(), from, to, amount, currency);
    }

    public Response transfer(String idempotencyKey, UUID from, UUID to, long amount, String currency) {
        Map<String, Object> body = new HashMap<>();
        body.put("fromAccountId", from.toString());
        body.put("toAccountId", to.toString());
        body.put("amount", amount);
        body.put("currency", currency);
        return given().contentType(ContentType.JSON).header("Idempotency-Key", idempotencyKey)
                .body(body).post("/transfers");
    }

    /** Opens a customer account and funds it from a fresh system account. */
    public UUID fundedCustomer(String currency, long amount) {
        UUID system = openAccount("SYSTEM", currency);
        UUID customer = openAccount("CUSTOMER", currency);
        if (amount > 0) {
            transfer(system, customer, amount, currency).then().statusCode(201);
        }
        return customer;
    }

    public long ledgerBalance(UUID account) {
        return ((Number) given().get("/accounts/{id}/balance", account).then().statusCode(200)
                .extract().path("ledgerBalance")).longValue();
    }

    public long availableBalance(UUID account) {
        return ((Number) given().get("/accounts/{id}/balance", account).then().statusCode(200)
                .extract().path("availableBalance")).longValue();
    }
}
