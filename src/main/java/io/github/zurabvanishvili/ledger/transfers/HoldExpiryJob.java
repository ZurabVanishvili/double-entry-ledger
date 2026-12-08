package io.github.zurabvanishvili.ledger.transfers;

import io.github.zurabvanishvili.ledger.common.RetryingTransactions;
import io.github.zurabvanishvili.ledger.ledger.Ledger;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Releases the reservation of holds past their deadline. One short transaction per hold, claimed with
 * FOR UPDATE SKIP LOCKED: safe to run on every instance at once without a distributed lock (ADR 0007), and each
 * transaction locks exactly one hold row and one balance row, so sweepers cannot deadlock with each other.
 */
@Component
public class HoldExpiryJob {

    private static final Logger log = LoggerFactory.getLogger(HoldExpiryJob.class);

    private final HoldRepository holds;
    private final Ledger ledger;
    private final RetryingTransactions transactions;
    private final Counter expired;
    private final int maxPerRun;
    private final Clock clock = Clock.systemUTC();

    HoldExpiryJob(HoldRepository holds, Ledger ledger, RetryingTransactions transactions, MeterRegistry registry,
            @Value("${ledger.holds.expiry-batch:1000}") int maxPerRun) {
        this.holds = holds;
        this.ledger = ledger;
        this.transactions = transactions;
        this.maxPerRun = maxPerRun;
        this.expired = Counter.builder("ledger.holds.expired").register(registry);
    }

    @Scheduled(fixedDelayString = "${ledger.holds.expiry-interval:PT10S}")
    void run() {
        int count = expireDue(clock.instant());
        if (count > 0) {
            log.info("Expired {} holds", count);
        }
    }

    /** Expires holds whose deadline is at or before {@code cutoff}; returns how many it expired. */
    public int expireDue(Instant cutoff) {
        int count = 0;
        while (count < maxPerRun) {
            boolean claimed = transactions.execute("hold_expiry", () -> holds.claimNextDue(cutoff)
                    .map(hold -> {
                        ledger.release(hold.payerAccountId(), hold.amount());
                        holds.close(hold.id(), "EXPIRED", null, null);
                        return true;
                    })
                    .orElse(false));
            if (!claimed) {
                break;
            }
            expired.increment();
            count++;
        }
        return count;
    }
}
