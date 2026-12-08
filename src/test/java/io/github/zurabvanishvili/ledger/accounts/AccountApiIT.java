package io.github.zurabvanishvili.ledger.accounts;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.notNullValue;

import io.github.zurabvanishvili.ledger.common.ProblemType;
import io.github.zurabvanishvili.ledger.support.IntegrationTest;
import io.restassured.http.ContentType;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AccountApiIT extends IntegrationTest {

    @Test
    void opened_account_can_be_read_back() {
        String id = given().contentType(ContentType.JSON)
                .body(Map.of("name", "merchant-0001", "type", "CUSTOMER", "currency", "EUR", "balanceShards", 8))
                .post("/accounts")
                .then().statusCode(201)
                .header("Location", notNullValue())
                .extract().path("id");

        given().get("/accounts/{id}", id).then().statusCode(200)
                .body("type", equalTo("CUSTOMER"))
                .body("currency", equalTo("EUR"))
                .body("balanceShards", equalTo(8));
    }

    @Test
    void invalid_request_returns_validation_problem_with_field_errors() {
        given().contentType(ContentType.JSON)
                .body(Map.of("name", "", "type", "CUSTOMER", "currency", "euro"))
                .post("/accounts")
                .then().statusCode(400)
                .contentType("application/problem+json")
                .body("type", equalTo(ProblemType.VALIDATION_FAILED.uri().toString()))
                .body("errors.field", hasItem("currency"))
                .body("errors.field", hasItem("name"));
    }

    @Test
    void unknown_currency_code_is_rejected() {
        given().contentType(ContentType.JSON)
                .body(Map.of("name", "x", "type", "CUSTOMER", "currency", "XYZ"))
                .post("/accounts")
                .then().statusCode(400)
                .body("type", equalTo(ProblemType.VALIDATION_FAILED.uri().toString()));
    }

    @Test
    void missing_account_returns_not_found_problem() {
        given().get("/accounts/{id}", UUID.randomUUID()).then().statusCode(404)
                .body("type", equalTo(ProblemType.ACCOUNT_NOT_FOUND.uri().toString()))
                .body("status", equalTo(404));
    }
}
