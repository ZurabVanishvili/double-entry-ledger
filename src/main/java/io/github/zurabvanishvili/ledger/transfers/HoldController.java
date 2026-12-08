package io.github.zurabvanishvili.ledger.transfers;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zurabvanishvili.ledger.idempotency.IdempotentExecutor;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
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
@RequestMapping("/holds")
class HoldController {

    private final HoldService service;
    private final ObjectMapper objectMapper;

    HoldController(HoldService service, ObjectMapper objectMapper) {
        this.service = service;
        this.objectMapper = objectMapper;
    }

    record AuthoriseRequest(
            @NotNull UUID payerAccountId,
            @NotNull UUID payeeAccountId,
            @NotNull @Positive @Max(1_000_000_000_000L) Long amount,
            @NotNull @Pattern(regexp = "[A-Z]{3}", message = "must be an ISO 4217 code") String currency,
            @Min(1) @Max(30L * 24 * 3600) Long expiresInSeconds) {
    }

    record CaptureRequest(@Positive Long amount) {
    }

    @PostMapping
    ResponseEntity<String> authorise(@RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody AuthoriseRequest request) throws JsonProcessingException {
        long ttl = request.expiresInSeconds() == null ? 7L * 24 * 3600 : request.expiresInSeconds();
        IdempotentExecutor.Result result = service.authorise(idempotencyKey, new HoldService.AuthoriseCommand(
                request.payerAccountId(), request.payeeAccountId(), request.amount(), request.currency(), ttl));
        String id = objectMapper.readTree(result.response().body()).path("id").asText();
        return ResponseEntity.status(result.response().status())
                .location(URI.create("/holds/" + id))
                .header("Idempotent-Replayed", String.valueOf(result.replayed()))
                .contentType(MediaType.APPLICATION_JSON)
                .body(result.response().body());
    }

    @GetMapping("/{id}")
    HoldView get(@PathVariable UUID id) {
        return service.get(id);
    }

    @PostMapping("/{id}/capture")
    HoldView capture(@PathVariable UUID id, @Valid @RequestBody(required = false) CaptureRequest request) {
        return service.capture(id, request == null ? null : request.amount());
    }

    @PostMapping("/{id}/void")
    HoldView voidHold(@PathVariable UUID id) {
        return service.voidHold(id);
    }
}
