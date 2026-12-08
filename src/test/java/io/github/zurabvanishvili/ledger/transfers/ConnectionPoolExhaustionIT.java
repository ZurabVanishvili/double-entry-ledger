package io.github.zurabvanishvili.ledger.transfers;

import static org.hamcrest.Matchers.equalTo;

import io.github.zurabvanishvili.ledger.common.ProblemType;
import io.github.zurabvanishvili.ledger.support.IntegrationTest;
import java.sql.Connection;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

/** When no database connection frees up in time the client must get a retryable 503, not a 500. */
@TestPropertySource(properties = {"spring.datasource.hikari.maximum-pool-size=1",
        "spring.datasource.hikari.connection-timeout=250"})
class ConnectionPoolExhaustionIT extends IntegrationTest {

    @Autowired
    DataSource dataSource;

    @Test
    void transfer_waiting_too_long_for_a_connection_gets_503_with_retry_after() throws Exception {
        UUID alice = api.fundedCustomer("EUR", 1_000);
        UUID bob = api.openAccount("CUSTOMER", "EUR");

        try (Connection ignored = dataSource.getConnection()) { // the only connection in the pool
            api.transfer(alice, bob, 100, "EUR").then()
                    .statusCode(503)
                    .header("Retry-After", "5")
                    .body("type", equalTo(ProblemType.STORAGE_UNAVAILABLE.uri().toString()));
        }
        api.transfer(alice, bob, 100, "EUR").then().statusCode(201);
    }
}
