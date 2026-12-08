package io.github.zurabvanishvili.ledger.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.zurabvanishvili.ledger.support.ConcurrentClient;
import io.github.zurabvanishvili.ledger.support.IntegrationTest;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

/**
 * The naive strategy (lock the debit account, then the credit account) deadlocks as soon as two transfers run in
 * opposite directions. PostgreSQL detects it and aborts a victim (SQLSTATE 40P01); the retry keeps the money
 * correct, but every deadlock costs at least deadlock_timeout (1 s by default) of latency.
 */
// deadlock_timeout is lowered for this test only, so each detected deadlock costs 50 ms instead of 1 s
@TestPropertySource(properties = {"ledger.concurrency-control=PESSIMISTIC_UNORDERED",
        "spring.datasource.hikari.connection-init-sql=SET deadlock_timeout = '50ms'"})
class UnorderedLockingIT extends IntegrationTest {

    @Autowired
    MeterRegistry meters;

    @Test
    void opposite_direction_transfers_deadlock_when_rows_are_locked_in_request_order() throws Exception {
        UUID a = api.fundedCustomer("EUR", 1_000_000);
        UUID b = api.fundedCustomer("EUR", 1_000_000);
        ConcurrentClient client = new ConcurrentClient(port);
        List<Callable<Integer>> tasks = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            boolean forward = i % 2 == 0;
            tasks.add(() -> forward ? client.transfer(a, b, 7, "EUR") : client.transfer(b, a, 5, "EUR"));
        }

        List<Integer> statuses = ConcurrentClient.runTogether(16, tasks);

        assertThat(meters.counter("ledger.deadlocks").count()).as("deadlocks detected by PostgreSQL").isPositive();
        // retries hide most of them from clients; whatever was acknowledged is exactly what was posted
        long ok = statuses.stream().filter(s -> s == 201).count();
        long okForward = 0;
        for (int i = 0; i < statuses.size(); i++) {
            if (statuses.get(i) == 201 && i % 2 == 0) {
                okForward++;
            }
        }
        long okBackward = ok - okForward;
        assertThat(statuses).allSatisfy(s -> assertThat(s).isIn(201, 503));
        assertThat(api.ledgerBalance(a)).isEqualTo(1_000_000 - okForward * 7 + okBackward * 5);
        assertThat(api.ledgerBalance(a) + api.ledgerBalance(b)).isEqualTo(2_000_000);
        LedgerAssertions.assertBalancesMatchPostings(jdbc, List.of(a, b));
    }
}
