package io.github.zurabvanishvili.ledger.ledger;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.time.Instant;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/accounts/{id}")
@Validated
class BalanceController {

    private final BalanceService service;

    BalanceController(BalanceService service) {
        this.service = service;
    }

    /**
     * Without {@code asOf}: current ledger and available balance. With {@code asOf}: the ledger balance at that
     * instant (holds are not historical, so there is no available balance in the past).
     */
    @GetMapping("/balance")
    Object balance(@PathVariable UUID id,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant asOf) {
        return asOf == null ? service.current(id) : service.asOf(id, asOf);
    }

    @GetMapping("/statement")
    BalanceService.StatementPage statement(@PathVariable UUID id,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "50") @Min(1) @Max(500) int limit) {
        return service.statement(id, cursor, limit);
    }
}
