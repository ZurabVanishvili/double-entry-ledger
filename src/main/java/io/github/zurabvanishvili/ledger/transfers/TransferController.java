package io.github.zurabvanishvili.ledger.transfers;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/transfers")
class TransferController {

    private final TransferService service;

    TransferController(TransferService service) {
        this.service = service;
    }

    record TransferRequest(
            @NotNull UUID fromAccountId,
            @NotNull UUID toAccountId,
            @NotNull @Positive @Max(1_000_000_000_000L) Long amount,
            @NotNull @Pattern(regexp = "[A-Z]{3}", message = "must be an ISO 4217 code") String currency,
            @Size(max = 100) String reference) {

        TransferService.TransferCommand toCommand() {
            return new TransferService.TransferCommand(fromAccountId, toAccountId, amount, currency, reference);
        }
    }

    @PostMapping
    ResponseEntity<TransferView> create(@Valid @RequestBody TransferRequest request) {
        TransferView view = service.transfer(request.toCommand());
        return ResponseEntity.created(URI.create("/transfers/" + view.id())).body(view);
    }

    @GetMapping("/{id}")
    TransferView get(@PathVariable UUID id) {
        return service.get(id);
    }

    @PostMapping("/{id}/reversal")
    TransferView reverse(@PathVariable UUID id) {
        return service.reverse(id);
    }
}
