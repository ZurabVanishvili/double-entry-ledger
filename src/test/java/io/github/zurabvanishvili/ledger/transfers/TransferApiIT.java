package io.github.zurabvanishvili.ledger.transfers;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;

import io.github.zurabvanishvili.ledger.common.ProblemType;
import io.github.zurabvanishvili.ledger.support.IntegrationTest;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class TransferApiIT extends IntegrationTest {

    @Test
    void transfer_moves_money_between_customer_accounts() {
        UUID alice = api.fundedCustomer("EUR", 10_000);
        UUID bob = api.openAccount("CUSTOMER", "EUR");

        String id = api.transfer(alice, bob, 2_500, "EUR").then().statusCode(201)
                .body("status", equalTo("POSTED"))
                .body("amount", equalTo(2500))
                .extract().path("id");

        assertThat(api.ledgerBalance(alice)).isEqualTo(7_500);
        assertThat(api.ledgerBalance(bob)).isEqualTo(2_500);
        given().get("/transfers/{id}", id).then().statusCode(200).body("fromAccountId", equalTo(alice.toString()));
    }

    @Test
    void transfer_exceeding_available_balance_is_rejected_and_changes_nothing() {
        UUID alice = api.fundedCustomer("EUR", 1_000);
        UUID bob = api.openAccount("CUSTOMER", "EUR");

        api.transfer(alice, bob, 1_001, "EUR").then().statusCode(422)
                .contentType("application/problem+json")
                .body("type", equalTo(ProblemType.INSUFFICIENT_FUNDS.uri().toString()))
                .body("available", equalTo(1000))
                .body("requested", equalTo(1001));

        assertThat(api.ledgerBalance(alice)).isEqualTo(1_000);
        assertThat(api.ledgerBalance(bob)).isZero();
    }

    @Test
    void cross_currency_transfer_is_rejected_with_problem_detail() {
        UUID eur = api.fundedCustomer("EUR", 1_000);
        UUID usd = api.openAccount("CUSTOMER", "USD");

        api.transfer(eur, usd, 100, "EUR").then().statusCode(422)
                .body("type", equalTo(ProblemType.CURRENCY_MISMATCH.uri().toString()))
                .body("title", equalTo("Cross-currency movements are not supported"))
                .body("accountId", equalTo(usd.toString()))
                .body("accountCurrency", equalTo("USD"))
                .body("requestCurrency", equalTo("EUR"));
        assertThat(api.ledgerBalance(eur)).isEqualTo(1_000);
    }

    @Test
    void transfer_to_the_same_account_is_rejected() {
        UUID alice = api.fundedCustomer("EUR", 1_000);
        api.transfer(alice, alice, 100, "EUR").then().statusCode(422)
                .body("type", equalTo(ProblemType.SAME_ACCOUNT.uri().toString()));
    }

    @Test
    void transfer_from_unknown_account_returns_not_found() {
        UUID bob = api.openAccount("CUSTOMER", "EUR");
        api.transfer(UUID.randomUUID(), bob, 100, "EUR").then().statusCode(404)
                .body("type", equalTo(ProblemType.ACCOUNT_NOT_FOUND.uri().toString()));
    }

    @Test
    void non_positive_amount_fails_validation() {
        UUID alice = api.fundedCustomer("EUR", 1_000);
        UUID bob = api.openAccount("CUSTOMER", "EUR");
        api.transfer(alice, bob, 0, "EUR").then().statusCode(400)
                .body("type", equalTo(ProblemType.VALIDATION_FAILED.uri().toString()))
                .body("errors.field", hasItem("amount"));
    }

    @Test
    void reversal_restores_balances_with_a_new_transaction_and_happens_once() {
        UUID alice = api.fundedCustomer("EUR", 1_000);
        UUID bob = api.openAccount("CUSTOMER", "EUR");
        String id = api.transfer(alice, bob, 400, "EUR").then().statusCode(201).extract().path("id");

        given().post("/transfers/{id}/reversal", id).then().statusCode(200)
                .body("status", equalTo("REVERSED"));
        assertThat(api.ledgerBalance(alice)).isEqualTo(1_000);
        assertThat(api.ledgerBalance(bob)).isZero();
        assertThat(jdbc.sql("select count(*) from postings where account_id = ?").param(bob).query(Long.class).single())
                .as("the original postings are kept; the reversal adds two more")
                .isEqualTo(2);

        given().post("/transfers/{id}/reversal", id).then().statusCode(409)
                .body("type", equalTo(ProblemType.ALREADY_REVERSED.uri().toString()));
    }

    @Test
    void reversal_is_rejected_when_the_recipient_already_spent_the_money() {
        UUID alice = api.fundedCustomer("EUR", 1_000);
        UUID bob = api.openAccount("CUSTOMER", "EUR");
        UUID carol = api.openAccount("CUSTOMER", "EUR");
        String id = api.transfer(alice, bob, 400, "EUR").then().statusCode(201).extract().path("id");
        api.transfer(bob, carol, 300, "EUR").then().statusCode(201);

        given().post("/transfers/{id}/reversal", id).then().statusCode(422)
                .body("type", equalTo(ProblemType.INSUFFICIENT_FUNDS.uri().toString()));
    }

    @Test
    void correlation_id_is_echoed() {
        given().header("X-Correlation-Id", "test-corr-1").get("/transfers/{id}", UUID.randomUUID())
                .then().statusCode(404).header("X-Correlation-Id", "test-corr-1");
    }
}
