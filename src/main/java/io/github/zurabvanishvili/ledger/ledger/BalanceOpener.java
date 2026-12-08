package io.github.zurabvanishvili.ledger.ledger;

import io.github.zurabvanishvili.ledger.accounts.AccountOpened;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** Creates an account's balance row(s) synchronously, inside the transaction that opens the account. */
@Component
class BalanceOpener {

    private final BalanceRepository balances;

    BalanceOpener(BalanceRepository balances) {
        this.balances = balances;
    }

    @EventListener
    void on(AccountOpened event) {
        balances.open(event.account().id(), event.account().type().name(), event.account().balanceShards());
    }
}
