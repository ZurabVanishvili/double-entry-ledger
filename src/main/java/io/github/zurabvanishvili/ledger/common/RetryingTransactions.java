package io.github.zurabvanishvili.ledger.common;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.SQLException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Runs a unit of work in its own database transaction and retries it when PostgreSQL aborts it for a transient
 * reason: deadlock victim (SQLSTATE 40P01), serialization failure (40001) or an optimistic version conflict.
 * The whole transaction is retried, never a single statement, so a retry can never observe partial state.
 */
@Component
public class RetryingTransactions {

    public static final String DEADLOCK = "40P01";
    public static final String SERIALIZATION_FAILURE = "40001";

    private static final Logger log = LoggerFactory.getLogger(RetryingTransactions.class);

    private final TransactionTemplate transactionTemplate;
    private final MeterRegistry meterRegistry;
    private final int maxAttempts;
    private final Counter deadlocks;

    RetryingTransactions(PlatformTransactionManager transactionManager, MeterRegistry meterRegistry,
            @Value("${ledger.retry.max-attempts:5}") int maxAttempts) {
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.meterRegistry = meterRegistry;
        this.maxAttempts = maxAttempts;
        this.deadlocks = Counter.builder("ledger.deadlocks")
                .description("Transactions aborted by PostgreSQL deadlock detection (SQLSTATE 40P01)")
                .register(meterRegistry);
    }

    public <T> T execute(String operation, Supplier<T> work) {
        for (int attempt = 1; ; attempt++) {
            try {
                return transactionTemplate.execute(status -> work.get());
            } catch (RuntimeException e) {
                String reason = transientReason(e);
                if (reason == null) {
                    throw e;
                }
                if (DEADLOCK.equals(sqlState(e))) {
                    deadlocks.increment();
                }
                if (attempt >= maxAttempts) {
                    meterRegistry.counter("ledger.tx.retry.exhausted", "operation", operation, "reason", reason)
                            .increment();
                    log.warn("{} aborted after {} attempts ({})", operation, attempt, reason);
                    throw new ApiException(ProblemType.CONCURRENCY_CONFLICT,
                            "The " + operation + " was not applied because of concurrent updates (" + reason + ")");
                }
                meterRegistry.counter("ledger.tx.retries", "operation", operation, "reason", reason).increment();
                backoff(attempt);
            }
        }
    }

    static String transientReason(Throwable e) {
        String state = sqlState(e);
        if (DEADLOCK.equals(state)) {
            return "deadlock";
        }
        if (SERIALIZATION_FAILURE.equals(state)) {
            return "serialization";
        }
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof OptimisticConflictException) {
                return "optimistic";
            }
        }
        return null;
    }

    public static String sqlState(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && sql.getSQLState() != null) {
                return sql.getSQLState();
            }
        }
        return null;
    }

    private static void backoff(int attempt) {
        try {
            Thread.sleep(ThreadLocalRandom.current().nextLong(1, 5L * attempt + 1));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while backing off", ie);
        }
    }
}
