package io.github.zurabvanishvili.ledger.reconciliation;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class ReconciliationJob {

    private final ReconciliationService service;

    ReconciliationJob(ReconciliationService service) {
        this.service = service;
    }

    @Scheduled(fixedDelayString = "${ledger.reconciliation.interval:PT10M}", initialDelayString = "PT1M")
    void run() {
        service.runIfNotRunningElsewhere();
    }
}
