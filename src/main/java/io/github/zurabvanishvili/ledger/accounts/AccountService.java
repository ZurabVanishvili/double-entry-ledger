package io.github.zurabvanishvili.ledger.accounts;

import io.github.zurabvanishvili.ledger.common.ApiException;
import io.github.zurabvanishvili.ledger.common.ProblemType;
import java.util.Currency;
import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class AccountService {

    private final AccountRepository repository;
    private final ApplicationEventPublisher events;

    AccountService(AccountRepository repository, ApplicationEventPublisher events) {
        this.repository = repository;
        this.events = events;
    }

    @Transactional
    public AccountInfo open(String name, AccountType type, String currency, int balanceShards) {
        try {
            Currency.getInstance(currency);
        } catch (IllegalArgumentException e) {
            throw new ApiException(ProblemType.VALIDATION_FAILED, "Unknown ISO 4217 currency code: " + currency);
        }
        AccountInfo account = repository.insert(UUID.randomUUID(), name, type, currency, balanceShards);
        events.publishEvent(new AccountOpened(account));
        return account;
    }
}
