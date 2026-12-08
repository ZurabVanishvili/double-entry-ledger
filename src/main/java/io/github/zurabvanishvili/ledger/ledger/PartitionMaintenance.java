package io.github.zurabvanishvili.ledger.ledger;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Keeps monthly postings partitions created {@code monthsAhead} months into the future. There is deliberately no
 * DEFAULT partition: a missing partition makes the insert fail loudly (the transfer is rejected, nothing is
 * written) instead of silently filling a default partition that later blocks creating the real one.
 * Creating a partition is idempotent, so every instance may run this.
 */
@Component
class PartitionMaintenance {

    private static final Logger log = LoggerFactory.getLogger(PartitionMaintenance.class);

    private final JdbcClient jdbc;
    private final int monthsAhead;
    private final Clock clock = Clock.systemUTC();

    PartitionMaintenance(JdbcClient jdbc, @Value("${ledger.partitions.months-ahead:3}") int monthsAhead) {
        this.jdbc = jdbc;
        this.monthsAhead = monthsAhead;
    }

    @EventListener(ApplicationReadyEvent.class)
    void onStartup() {
        ensurePartitions();
    }

    @Scheduled(cron = "${ledger.partitions.cron:0 17 3 * * *}", zone = "UTC")
    void ensurePartitions() {
        LocalDate thisMonth = LocalDate.now(clock.withZone(ZoneOffset.UTC)).withDayOfMonth(1);
        Integer created = jdbc.sql("select ensure_postings_partitions(:from, :months)")
                .param("from", thisMonth).param("months", monthsAhead + 1)
                .query(Integer.class).single();
        if (created != null && created > 0) {
            log.info("Created {} postings partitions (through {} months ahead)", created, monthsAhead);
        }
    }
}
