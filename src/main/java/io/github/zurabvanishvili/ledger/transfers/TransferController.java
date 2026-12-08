package io.github.zurabvanishvili.ledger.transfers;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zurabvanishvili.ledger.idempotency.IdempotentExecutor;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/transfers")
class TransferController {

    private final TransferService service;
    private final ObjectMapper objectMapper;

    TransferController(TransferService service, ObjectMapper objectMapper) {
        this.service = service;
        this.objectMapper = objectMapper;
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

    /** A replay returns the stored status and body unchanged, marked with {@code Idempotent-Replayed: true}. */
    @PostMapping
    ResponseEntity<String> create(@RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody TransferRequest request) throws JsonProcessingException {
        IdempotentExecutor.Result result = service.transfer(idempotencyKey, request.toCommand());
        String id = objectMapper.readTree(result.response().body()).path("id").asText();
        return ResponseEntity.status(result.response().status())
                .location(URI.create("/transfers/" + id))
                .header("Idempotent-Replayed", String.valueOf(result.replayed()))
                .contentType(MediaType.APPLICATION_JSON)
                .body(result.response().body());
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
