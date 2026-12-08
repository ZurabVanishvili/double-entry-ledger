package io.github.zurabvanishvili.ledger.reconciliation;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class ReconciliationRepository {

    private final JdbcClient jdbc;

    ReconciliationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void save(ReconciliationReport report) {
        jdbc.sql("""
                        insert into reconciliation_runs (id, started_at, finished_at, accounts_checked,
                                                         currencies_checked, discrepancy_count, status)
                        values (:id, :started, :finished, :accounts, :currencies, :count, :status)""")
                .param("id", report.id()).param("started", report.startedAt().atOffset(ZoneOffset.UTC))
                .param("finished", report.finishedAt().atOffset(ZoneOffset.UTC))
                .param("accounts", report.accountsChecked()).param("currencies", report.currenciesChecked())
                .param("count", report.discrepancyCount()).param("status", report.status())
                .update();
        for (Discrepancy d : report.discrepancies()) {
            jdbc.sql("""
                            insert into reconciliation_discrepancies (run_id, kind, account_id, currency, expected, actual)
                            values (:run, :kind, :account, :currency, :expected, :actual)""")
                    .param("run", report.id()).param("kind", d.kind()).param("account", d.accountId())
                    .param("currency", d.currency()).param("expected", d.expected()).param("actual", d.actual())
                    .update();
        }
    }

    Optional<ReconciliationReport> latest() {
        return jdbc.sql("""
                        select id, started_at, finished_at, status, accounts_checked, currencies_checked, discrepancy_count
                          from reconciliation_runs order by started_at desc limit 1""")
                .query((rs, n) -> new ReconciliationReport(rs.getObject("id", UUID.class),
                        rs.getObject("started_at", OffsetDateTime.class).toInstant(),
                        rs.getObject("finished_at", OffsetDateTime.class).toInstant(), rs.getString("status"),
                        rs.getLong("accounts_checked"), rs.getInt("currencies_checked"), rs.getInt("discrepancy_count"),
                        List.of()))
                .optional()
                .map(r -> new ReconciliationReport(r.id(), r.startedAt(), r.finishedAt(), r.status(),
                        r.accountsChecked(), r.currenciesChecked(), r.discrepancyCount(), discrepancies(r.id())));
    }

    private List<Discrepancy> discrepancies(UUID runId) {
        return jdbc.sql("""
                        select kind, account_id, currency, expected, actual
                          from reconciliation_discrepancies where run_id = :run order by id limit 1000""")
                .param("run", runId)
                .query((rs, n) -> new Discrepancy(rs.getString(1), rs.getObject(2, UUID.class), rs.getString(3),
                        rs.getLong(4), rs.getLong(5)))
                .list();
    }
}
