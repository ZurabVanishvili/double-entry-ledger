package io.github.zurabvanishvili.ledger.accounts;

import io.github.zurabvanishvili.ledger.common.ApiException;
import io.github.zurabvanishvili.ledger.common.ProblemType;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Service;

/**
 * Read access to account metadata for other modules. Accounts are immutable, so entries are cached forever once
 * seen: a transfer does not pay a round trip to read the type, currency and shard count of its accounts.
 */
@Service
public class AccountCatalog {

    private final AccountRepository repository;
    private final Map<UUID, AccountInfo> cache = new ConcurrentHashMap<>();

    AccountCatalog(AccountRepository repository) {
        this.repository = repository;
    }

    public Optional<AccountInfo> find(UUID id) {
        AccountInfo cached = cache.get(id);
        if (cached != null) {
            return Optional.of(cached);
        }
        Optional<AccountInfo> loaded = repository.find(id);
        loaded.ifPresent(a -> cache.put(id, a));
        return loaded;
    }

    public AccountInfo require(UUID id) {
        return find(id).orElseThrow(() -> new ApiException(ProblemType.ACCOUNT_NOT_FOUND, "Account " + id + " does not exist",
                Map.of("accountId", id)));
    }
}
