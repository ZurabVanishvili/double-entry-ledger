package io.github.zurabvanishvili.ledger.reconciliation;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

import io.github.zurabvanishvili.ledger.support.IntegrationTest;
import io.micrometer.core.instrument.MeterRegistry;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class ReconciliationIT extends IntegrationTest {

    @Autowired
    MeterRegistry meters;

    @Test
    void reconciliation_detects_a_corrupted_balance_row_and_exports_it_as_a_metric() {
        UUID alice = api.fundedCustomer("EUR", 1_000);
        UUID bob = api.openAccount("CUSTOMER", "EUR");
        api.transfer(alice, bob, 250, "EUR").then().statusCode(201);
        assertThat(discrepanciesFor(runReconciliation(), bob)).isEmpty();

        // simulate a bug or a manual "fix" that edits a balance without a journal entry
        jdbc.sql("update account_balances set balance = balance + 50 where account_id = ?").param(bob).update();
        try {
            JsonPath report = runReconciliation();
            assertThat(report.getString("status")).isEqualTo("DISCREPANCIES");
            List<Map<String, Object>> found = discrepanciesFor(report, bob);
            assertThat(found).singleElement().satisfies(d -> {
                assertThat(d.get("kind")).isEqualTo("BALANCE_MISMATCH");
                assertThat(((Number) d.get("expected")).longValue()).isEqualTo(250);
                assertThat(((Number) d.get("actual")).longValue()).isEqualTo(300);
            });
            assertThat(meters.get("ledger.reconciliation.discrepancies").gauge().value()).isGreaterThanOrEqualTo(1);
            given().get("/reconciliation/latest").then().statusCode(200)
                    .body("id", equalTo(report.getString("id")));
        } finally {
            jdbc.sql("update account_balances set balance = balance - 50 where account_id = ?").param(bob).update();
        }
        assertThat(discrepanciesFor(runReconciliation(), bob)).isEmpty();
    }

    @Test
    void reconciliation_detects_a_reservation_without_an_active_hold() {
        UUID payer = api.fundedCustomer("EUR", 1_000);
        UUID merchant = api.openAccount("CUSTOMER", "EUR");
        given().contentType(ContentType.JSON).header("Idempotency-Key", UUID.randomUUID().toString())
                .body(Map.of("payerAccountId", payer.toString(), "payeeAccountId", merchant.toString(),
                        "amount", 300, "currency", "EUR"))
                .post("/holds").then().statusCode(201);
        assertThat(discrepanciesFor(runReconciliation(), payer)).isEmpty();

        jdbc.sql("update account_balances set reserved = reserved + 1 where account_id = ?").param(payer).update();
        try {
            assertThat(discrepanciesFor(runReconciliation(), payer)).singleElement()
                    .satisfies(d -> assertThat(d.get("kind")).isEqualTo("RESERVED_MISMATCH"));
        } finally {
            jdbc.sql("update account_balances set reserved = reserved - 1 where account_id = ?").param(payer).update();
        }
    }

    private static JsonPath runReconciliation() {
        return given().post("/reconciliation/run").then().statusCode(200).extract().jsonPath();
    }

    private static List<Map<String, Object>> discrepanciesFor(JsonPath report, UUID account) {
        List<Map<String, Object>> all = report.getList("discrepancies");
        return all.stream().filter(d -> account.toString().equals(d.get("accountId"))).toList();
    }
}
