package io.github.zurabvanishvili.ledger.ledger;

import io.github.zurabvanishvili.ledger.accounts.AccountCatalog;
import io.github.zurabvanishvili.ledger.accounts.AccountInfo;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class BalanceService {

    private final AccountCatalog accounts;
    private final BalanceRepository balances;
    private final HistoryRepository history;

    BalanceService(AccountCatalog accounts, BalanceRepository balances, HistoryRepository history) {
        this.accounts = accounts;
        this.balances = balances;
        this.history = history;
    }

    record CurrentBalance(UUID accountId, String currency, long ledgerBalance, long availableBalance) {
    }

    record HistoricalBalance(UUID accountId, String currency, Instant asOf, long ledgerBalance) {
    }

    record StatementPage(UUID accountId, String currency, List<StatementLine> lines, String nextCursor) {
    }

    CurrentBalance current(UUID accountId) {
        AccountInfo account = accounts.require(accountId);
        BalanceRepository.Totals totals = balances.totals(accountId);
        return new CurrentBalance(accountId, account.currency(), totals.ledger(), totals.available());
    }

    @Transactional(readOnly = true)
    HistoricalBalance asOf(UUID accountId, Instant asOf) {
        AccountInfo account = accounts.require(accountId);
        return new HistoricalBalance(accountId, account.currency(), asOf, history.sumPostingsUpTo(accountId, asOf));
    }

    StatementPage statement(UUID accountId, String cursor, int limit) {
        AccountInfo account = accounts.require(accountId);
        StatementCursor after = cursor == null ? null : StatementCursor.decode(cursor);
        List<StatementLine> lines = history.statementPage(accountId, after, limit + 1);
        String next = null;
        if (lines.size() > limit) {
            lines = lines.subList(0, limit);
            StatementLine last = lines.getLast();
            next = new StatementCursor(last.postedAt(), last.postingId()).encode();
        }
        return new StatementPage(accountId, account.currency(), lines, next);
    }
}
