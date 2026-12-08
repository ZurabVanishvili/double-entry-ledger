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

/** Optimistic versioning stays correct under contention but pays with retries, and gives up after the limit. */
@TestPropertySource(properties = "ledger.concurrency-control=OPTIMISTIC")
class OptimisticLockingIT extends IntegrationTest {

    @Autowired
    MeterRegistry meters;

    @Test
    void contended_transfers_are_retried_and_money_is_conserved() throws Exception {
        UUID a = api.fundedCustomer("EUR", 1_000_000);
        UUID b = api.fundedCustomer("EUR", 1_000_000);
        ConcurrentClient client = new ConcurrentClient(port);
        List<Callable<Integer>> tasks = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            boolean forward = i % 2 == 0;
            tasks.add(() -> forward ? client.transfer(a, b, 7, "EUR") : client.transfer(b, a, 5, "EUR"));
        }

        List<Integer> statuses = ConcurrentClient.runTogether(32, tasks);

        double retries = meters.find("ledger.tx.retries").tag("reason", "optimistic").counters().stream()
                .mapToDouble(c -> c.count()).sum();
        assertThat(retries).as("optimistic conflicts retried").isPositive();
        assertThat(statuses).allSatisfy(s -> assertThat(s).isIn(201, 503));
        long okForward = 0;
        long okBackward = 0;
        for (int i = 0; i < statuses.size(); i++) {
            if (statuses.get(i) == 201) {
                if (i % 2 == 0) {
                    okForward++;
                } else {
                    okBackward++;
                }
            }
        }
        assertThat(api.ledgerBalance(a)).isEqualTo(1_000_000 - okForward * 7 + okBackward * 5);
        assertThat(api.ledgerBalance(a) + api.ledgerBalance(b)).isEqualTo(2_000_000);
        assertThat(meters.counter("ledger.deadlocks").count()).isZero();
        LedgerAssertions.assertBalancesMatchPostings(jdbc, List.of(a, b));
    }
}
