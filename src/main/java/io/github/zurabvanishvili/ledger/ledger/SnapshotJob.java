package io.github.zurabvanishvili.ledger.ledger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Builds end-of-day balance snapshots for every complete UTC day, one day per transaction.
 * <p>
 * A day is only built once it ended more than {@code grace} ago. posted_at is the transaction's start time, so a
 * transaction that started at 23:59:59 may commit after midnight; the grace period must exceed the longest
 * possible transaction (bounded by statement and idle-in-transaction timeouts) or that late posting would be
 * missing from the snapshot (ADR 0006).
 */
@Component
class SnapshotJob {

    private static final Logger log = LoggerFactory.getLogger(SnapshotJob.class);

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final Duration grace;
    private final Clock clock = Clock.systemUTC();

    SnapshotJob(JdbcClient jdbc, TransactionTemplate tx, @Value("${ledger.snapshots.grace:PT5M}") Duration grace) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.grace = grace;
    }

    @Scheduled(fixedDelayString = "${ledger.snapshots.interval:PT15M}", initialDelayString = "PT30S")
    void run() {
        buildCompleteDays(clock.instant());
    }

    /** Builds every day that ended at least {@code grace} before {@code now}; returns the number of days built. */
    int buildCompleteDays(Instant now) {
        LocalDate lastBuildable = now.minus(grace).atZone(ZoneOffset.UTC).toLocalDate().minusDays(1);
        int days = 0;
        while (true) {
            LocalDate last = jdbc.sql("select last_day from snapshot_progress where id = 1")
                    .query(LocalDate.class).single();
            LocalDate next = last.plusDays(1);
            if (next.isAfter(lastBuildable)) {
                return days;
            }
            Integer written = tx.execute(s -> jdbc.sql("select build_balance_snapshots(:day)").param("day", next)
                    .query(Integer.class).single());
            log.info("Built balance snapshots for {} ({} accounts)", next, written);
            days++;
        }
    }
}
