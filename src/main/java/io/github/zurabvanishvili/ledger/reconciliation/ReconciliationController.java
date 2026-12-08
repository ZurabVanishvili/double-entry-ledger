package io.github.zurabvanishvili.ledger.reconciliation;

import io.github.zurabvanishvili.ledger.common.ApiException;
import io.github.zurabvanishvili.ledger.common.ProblemType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/reconciliation")
class ReconciliationController {

    private final ReconciliationService service;

    ReconciliationController(ReconciliationService service) {
        this.service = service;
    }

    @PostMapping("/run")
    ReconciliationReport run() {
        return service.run();
    }

    @GetMapping("/latest")
    ReconciliationReport latest() {
        return service.latest().orElseThrow(() -> new ApiException(ProblemType.RECONCILIATION_NOT_RUN,
                "No reconciliation has run yet; POST /reconciliation/run"));
    }
}
