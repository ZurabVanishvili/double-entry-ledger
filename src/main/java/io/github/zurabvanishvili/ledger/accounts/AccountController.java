package io.github.zurabvanishvili.ledger.accounts;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.time.Instant;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/accounts")
class AccountController {

    private final AccountService service;
    private final AccountCatalog catalog;

    AccountController(AccountService service, AccountCatalog catalog) {
        this.service = service;
        this.catalog = catalog;
    }

    record CreateAccountRequest(
            @NotBlank @Size(max = 100) String name,
            @NotNull AccountType type,
            @NotNull @Pattern(regexp = "[A-Z]{3}", message = "must be an ISO 4217 code") String currency,
            @Min(1) @Max(64) Integer balanceShards) {
    }

    record AccountResponse(UUID id, String name, AccountType type, String currency, int balanceShards,
            Instant createdAt) {

        static AccountResponse of(AccountInfo a) {
            return new AccountResponse(a.id(), a.name(), a.type(), a.currency(), a.balanceShards(), a.createdAt());
        }
    }

    @PostMapping
    ResponseEntity<AccountResponse> open(@Valid @RequestBody CreateAccountRequest request) {
        int shards = request.balanceShards() == null ? 1 : request.balanceShards();
        AccountInfo account = service.open(request.name(), request.type(), request.currency(), shards);
        return ResponseEntity.created(URI.create("/accounts/" + account.id())).body(AccountResponse.of(account));
    }

    @GetMapping("/{id}")
    AccountResponse get(@PathVariable UUID id) {
        return AccountResponse.of(catalog.require(id));
    }
}
