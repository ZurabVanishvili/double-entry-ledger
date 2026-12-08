package io.github.zurabvanishvili.ledger.idempotency;

import java.time.Clock;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Keys are kept for a bounded retention window (24 h by default); clients must not retry after it. */
@Component
class IdempotencyKeyCleanup {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyKeyCleanup.class);

    private final IdempotencyRepository repository;
    private final Duration retention;
    private final Clock clock;

    IdempotencyKeyCleanup(IdempotencyRepository repository,
            @Value("${ledger.idempotency.retention:PT24H}") Duration retention) {
        this.repository = repository;
        this.retention = retention;
        this.clock = Clock.systemUTC();
    }

    @Scheduled(fixedDelayString = "${ledger.idempotency.cleanup-interval:PT1H}", initialDelayString = "PT1M")
    void deleteExpired() {
        int deleted = repository.deleteOlderThan(clock.instant().minus(retention));
        if (deleted > 0) {
            log.info("Deleted {} idempotency keys older than {}", deleted, retention);
        }
    }
}
