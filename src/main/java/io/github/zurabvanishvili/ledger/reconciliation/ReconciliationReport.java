package io.github.zurabvanishvili.ledger.reconciliation;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

record ReconciliationReport(UUID id, Instant startedAt, Instant finishedAt, String status, long accountsChecked,
        int currenciesChecked, int discrepancyCount, List<Discrepancy> discrepancies) {
}
