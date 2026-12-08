package io.github.zurabvanishvili.ledger.ledger;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

import io.github.zurabvanishvili.ledger.common.ProblemType;
import io.github.zurabvanishvili.ledger.support.IntegrationTest;
import io.restassured.path.json.JsonPath;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class StatementApiIT extends IntegrationTest {

    @Test
    void statement_pages_with_a_keyset_cursor_without_gaps_or_duplicates() {
        UUID alice = api.fundedCustomer("EUR", 10_000);
        UUID bob = api.openAccount("CUSTOMER", "EUR");
        for (int i = 1; i <= 5; i++) {
            api.transfer(alice, bob, i, "EUR").then().statusCode(201);
        }

        List<Long> amounts = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        do {
            var request = given().queryParam("limit", 2);
            if (cursor != null) {
                request.queryParam("cursor", cursor);
            }
            JsonPath page = request.get("/accounts/{id}/statement", alice).then().statusCode(200).extract().jsonPath();
            page.getList("lines.amount", Long.class).forEach(amounts::add);
            cursor = page.getString("nextCursor");
            pages++;
        } while (cursor != null);

        // 1 funding credit + 5 debits, newest first
        assertThat(amounts).containsExactly(-5L, -4L, -3L, -2L, -1L, 10_000L);
        assertThat(pages).isEqualTo(3);
    }

    @Test
    void balance_as_of_returns_the_historical_ledger_balance() {
        UUID alice = api.fundedCustomer("EUR", 1_000);
        UUID bob = api.openAccount("CUSTOMER", "EUR");
        Instant before = Instant.now();
        api.transfer(alice, bob, 300, "EUR").then().statusCode(201);

        given().queryParam("asOf", before.toString()).get("/accounts/{id}/balance", alice)
                .then().statusCode(200).body("ledgerBalance", equalTo(1000));
        given().get("/accounts/{id}/balance", alice)
                .then().statusCode(200).body("ledgerBalance", equalTo(700)).body("availableBalance", equalTo(700));
    }

    @Test
    void garbage_cursor_is_a_malformed_request() {
        UUID alice = api.fundedCustomer("EUR", 1_000);
        given().queryParam("cursor", "not-a-cursor").get("/accounts/{id}/statement", alice)
                .then().statusCode(400).body("type", equalTo(ProblemType.MALFORMED_REQUEST.uri().toString()));
    }
}
