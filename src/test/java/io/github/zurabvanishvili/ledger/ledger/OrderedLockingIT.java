package io.github.zurabvanishvili.ledger.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.zurabvanishvili.ledger.support.ConcurrentClient;
import io.github.zurabvanishvili.ledger.support.IntegrationTest;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Default strategy (PESSIMISTIC_ORDERED) under contention: no deadlocks, money conserved, invariants hold. */
class OrderedLockingIT extends IntegrationTest {

    @Autowired
    MeterRegistry meters;

    @Test
    void opposite_direction_transfers_on_the_same_pair_never_deadlock() throws Exception {
        UUID a = api.fundedCustomer("EUR", 1_000_000);
        UUID b = api.fundedCustomer("EUR", 1_000_000);
        double deadlocksBefore = deadlocks();
        ConcurrentClient client = new ConcurrentClient(port);

        List<Callable<Integer>> tasks = new ArrayList<>();
        for (int i = 0; i < 400; i++) {
            boolean forward = i % 2 == 0;
            tasks.add(() -> forward ? client.transfer(a, b, 7, "EUR") : client.transfer(b, a, 5, "EUR"));
        }
        List<Integer> statuses = ConcurrentClient.runTogether(32, tasks);

        assertThat(statuses).containsOnly(201);
        assertThat(deadlocks() - deadlocksBefore).isZero();
        assertThat(api.ledgerBalance(a) + api.ledgerBalance(b)).isEqualTo(2_000_000);
        assertThat(api.ledgerBalance(a)).isEqualTo(1_000_000 - 200 * 7 + 200 * 5);
        LedgerAssertions.assertBalancesMatchPostings(jdbc, List.of(a, b));
    }

    @Test
    void concurrent_transfers_between_overlapping_account_pairs_conserve_money() throws Exception {
        List<UUID> accounts = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            accounts.add(api.fundedCustomer("EUR", 10_000));
        }
        Random random = new Random(42);
        ConcurrentClient client = new ConcurrentClient(port);
        List<Callable<Integer>> tasks = new ArrayList<>();
        for (int i = 0; i < 1_000; i++) {
            UUID from = accounts.get(random.nextInt(accounts.size()));
            UUID to = accounts.get(random.nextInt(accounts.size()));
            long amount = 1 + random.nextInt(3_000); // large enough that some transfers must be refused
            tasks.add(() -> client.transfer(from, to, amount, "EUR"));
        }
        double deadlocksBefore = deadlocks();

        Map<Integer, Long> byStatus = ConcurrentClient.runTogether(32, tasks).stream()
                .collect(Collectors.groupingBy(s -> s, Collectors.counting()));

        assertThat(byStatus.keySet()).isSubsetOf(201, 422); // ok, same-account or insufficient funds
        assertThat(byStatus.get(201)).isPositive();
        assertThat(deadlocks() - deadlocksBefore).isZero();
        long total = accounts.stream().mapToLong(api::ledgerBalance).sum();
        assertThat(total).isEqualTo(60_000);
        LedgerAssertions.assertBalancesMatchPostings(jdbc, accounts);
        LedgerAssertions.assertNoNegativeCustomerBalance(jdbc);
        LedgerAssertions.assertJournalNetsToZeroPerCurrency(jdbc);
    }

    private double deadlocks() {
        return meters.counter("ledger.deadlocks").count();
    }
}
