package io.github.zurabvanishvili.ledger.reconciliation;

import io.github.zurabvanishvili.ledger.ledger.LedgerAudit;
import io.github.zurabvanishvili.ledger.transfers.HoldAudit;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Three checks, all in one read-only REPEATABLE READ transaction (one MVCC snapshot, no locks, writers are not
 * blocked):
 * <ol>
 * <li>per account: materialised balance (sum over shards) == sum of postings</li>
 * <li>per currency: sum of all postings == 0</li>
 * <li>per account: reserved == sum of ACTIVE holds</li>
 * </ol>
 * The result is stored and exported as {@code ledger.reconciliation.discrepancies}.
 */
@Service
class ReconciliationService {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationService.class);
    /** Advisory lock key so that only one instance runs the scheduled reconciliation at a time. */
    private static final long LOCK_KEY = 0x4C45444745524CL;

    private final LedgerAudit ledger;
    private final HoldAudit holds;
    private final ReconciliationRepository repository;
    private final JdbcClient jdbc;
    private final TransactionTemplate snapshotTx;
    private final TransactionTemplate writeTx;
    private final AtomicInteger lastDiscrepancies = new AtomicInteger();
    private final Timer duration;
    private final MeterRegistry registry;

    ReconciliationService(LedgerAudit ledger, HoldAudit holds, ReconciliationRepository repository, JdbcClient jdbc,
            PlatformTransactionManager transactionManager, MeterRegistry registry) {
        this.ledger = ledger;
        this.holds = holds;
        this.repository = repository;
        this.jdbc = jdbc;
        this.snapshotTx = new TransactionTemplate(transactionManager);
        this.snapshotTx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.snapshotTx.setReadOnly(true);
        // always its own transaction: joining an outer READ COMMITTED transaction would silently drop the isolation
        this.snapshotTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.writeTx = new TransactionTemplate(transactionManager);
        this.registry = registry;
        Gauge.builder("ledger.reconciliation.discrepancies", lastDiscrepancies, AtomicInteger::get)
                .description("Discrepancies found by the latest reconciliation run")
                .register(registry);
        this.duration = Timer.builder("ledger.reconciliation.duration").register(registry);
    }

    ReconciliationReport run() {
        return duration.record(() -> {
            Instant started = Instant.now();
            ReconciliationReport report = snapshotTx.execute(s -> check(started));
            writeTx.executeWithoutResult(s -> repository.save(report));
            record(report);
            return report;
        });
    }

    /** Scheduled variant: skipped when another instance holds the reconciliation lock. */
    Optional<ReconciliationReport> runIfNotRunningElsewhere() {
        return writeTx.execute(s -> {
            boolean locked = jdbc.sql("select pg_try_advisory_xact_lock(:key)").param("key", LOCK_KEY)
                    .query(Boolean.class).single();
            return locked ? Optional.of(run()) : Optional.<ReconciliationReport>empty();
        });
    }

    Optional<ReconciliationReport> latest() {
        return repository.latest();
    }

    private ReconciliationReport check(Instant started) {
        List<Discrepancy> found = new ArrayList<>();
        for (LedgerAudit.BalanceMismatch m : ledger.balanceMismatches()) {
            found.add(new Discrepancy("BALANCE_MISMATCH", m.accountId(), m.currency(), m.journalSum(), m.materialised()));
        }
        for (LedgerAudit.CurrencyImbalance c : ledger.currencyImbalances()) {
            found.add(new Discrepancy("CURRENCY_NOT_ZERO", null, c.currency(), 0, c.sum()));
        }
        Map<UUID, Long> reserved = ledger.reservedByAccount();
        Map<UUID, Long> active = holds.activeHoldAmountsByPayer();
        Set<UUID> accounts = new HashSet<>(reserved.keySet());
        accounts.addAll(active.keySet());
        for (UUID account : accounts) {
            long expected = active.getOrDefault(account, 0L);
            long actual = reserved.getOrDefault(account, 0L);
            if (expected != actual) {
                found.add(new Discrepancy("RESERVED_MISMATCH", account, null, expected, actual));
            }
        }
        return new ReconciliationReport(UUID.randomUUID(), started, Instant.now(),
                found.isEmpty() ? "CLEAN" : "DISCREPANCIES", ledger.accountCount(), ledger.currencies().size(),
                found.size(), found);
    }

    private void record(ReconciliationReport report) {
        lastDiscrepancies.set(report.discrepancyCount());
        registry.counter("ledger.reconciliation.runs", "status", report.status()).increment();
        if (report.discrepancyCount() > 0) {
            log.error("Reconciliation {} found {} discrepancies: {}", report.id(), report.discrepancyCount(),
                    report.discrepancies().subList(0, Math.min(10, report.discrepancies().size())));
        } else {
            log.info("Reconciliation {} clean: {} accounts, {} currencies", report.id(), report.accountsChecked(),
                    report.currenciesChecked());
        }
    }
}
