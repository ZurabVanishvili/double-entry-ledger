package io.github.zurabvanishvili.ledger.ledger;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

import io.github.zurabvanishvili.ledger.common.ProblemType;
import io.github.zurabvanishvili.ledger.support.ConcurrentClient;
import io.github.zurabvanishvili.ledger.support.IntegrationTest;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.Test;

class HotAccountShardingIT extends IntegrationTest {

    @Test
    void concurrent_credits_to_a_sharded_account_sum_correctly_and_spread_over_shards() throws Exception {
        UUID merchant = api.openAccount("CUSTOMER", "EUR", 16);
        List<UUID> payers = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            payers.add(api.fundedCustomer("EUR", 100_000));
        }
        ConcurrentClient client = new ConcurrentClient(port);
        List<Callable<Integer>> tasks = new ArrayList<>();
        for (int i = 0; i < 800; i++) {
            UUID payer = payers.get(i % payers.size());
            tasks.add(() -> client.transfer(payer, merchant, 3, "EUR"));
        }

        assertThat(ConcurrentClient.runTogether(32, tasks)).containsOnly(201);

        assertThat(api.ledgerBalance(merchant)).isEqualTo(2_400);
        long shardsUsed = jdbc.sql("select count(*) from account_balances where account_id = ? and balance > 0")
                .param(merchant).query(Long.class).single();
        assertThat(shardsUsed).as("credits land on random shards").isGreaterThan(8);
        LedgerAssertions.assertBalancesMatchPostings(jdbc, List.of(merchant));
    }

    @Test
    void debit_from_a_hot_account_drains_several_shards_and_never_overdraws() {
        UUID merchant = api.openAccount("CUSTOMER", "EUR", 8);
        UUID payer = api.fundedCustomer("EUR", 10_000);
        UUID payout = api.openAccount("CUSTOMER", "EUR");
        for (int i = 0; i < 40; i++) {
            api.transfer(payer, merchant, 25, "EUR").then().statusCode(201);
        }
        assertThat(api.ledgerBalance(merchant)).isEqualTo(1_000);

        api.transfer(merchant, payout, 1_001, "EUR").then().statusCode(422)
                .body("type", equalTo(ProblemType.INSUFFICIENT_FUNDS.uri().toString()))
                .body("available", equalTo(1000));
        api.transfer(merchant, payout, 1_000, "EUR").then().statusCode(201);

        assertThat(api.ledgerBalance(merchant)).isZero();
        assertThat(jdbc.sql("select count(*) from account_balances where account_id = ? and balance <> 0")
                .param(merchant).query(Long.class).single()).isZero();
        given().get("/accounts/{id}/balance", payout).then().body("ledgerBalance", equalTo(1000));
        LedgerAssertions.assertBalancesMatchPostings(jdbc, List.of(merchant, payout));
    }
}
