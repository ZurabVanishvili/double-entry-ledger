package io.github.zurabvanishvili.ledger.transfers;

import io.github.zurabvanishvili.ledger.accounts.AccountCatalog;
import io.github.zurabvanishvili.ledger.accounts.AccountInfo;
import io.github.zurabvanishvili.ledger.common.ApiException;
import io.github.zurabvanishvili.ledger.common.ProblemType;
import io.github.zurabvanishvili.ledger.common.RetryingTransactions;
import io.github.zurabvanishvili.ledger.idempotency.IdempotentExecutor;
import io.github.zurabvanishvili.ledger.ledger.JournalEntry;
import io.github.zurabvanishvili.ledger.ledger.Ledger;
import io.github.zurabvanishvili.ledger.ledger.PostedTransaction;
import io.github.zurabvanishvili.ledger.ledger.PostingLeg;
import io.github.zurabvanishvili.ledger.ledger.TransactionKind;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
class TransferService {

    private final AccountCatalog accounts;
    private final Ledger ledger;
    private final TransferRepository transfers;
    private final RetryingTransactions transactions;
    private final OperationMetrics metrics;
    private final IdempotentExecutor idempotency;

    TransferService(AccountCatalog accounts, Ledger ledger, TransferRepository transfers,
            RetryingTransactions transactions, OperationMetrics metrics, IdempotentExecutor idempotency) {
        this.accounts = accounts;
        this.ledger = ledger;
        this.transfers = transfers;
        this.transactions = transactions;
        this.metrics = metrics;
        this.idempotency = idempotency;
    }

    record TransferCommand(UUID fromAccountId, UUID toAccountId, long amount, String currency, String reference) {
    }

    static final String SCOPE = "POST /transfers";

    /**
     * One database transaction holds the idempotency key, the journal entry and the stored response; a transient
     * abort (deadlock victim, optimistic conflict) retries all of it.
     */
    IdempotentExecutor.Result transfer(String idempotencyKey, TransferCommand command) {
        IdempotentExecutor.requireValidKey(idempotencyKey);
        return metrics.timed("transfer", () -> transactions.execute("transfer",
                () -> idempotency.execute(SCOPE, idempotencyKey, command, 201, () -> post(command))));
    }

    private TransferView post(TransferCommand command) {
        if (command.fromAccountId().equals(command.toAccountId())) {
            throw new ApiException(ProblemType.SAME_ACCOUNT, "A transfer needs two different accounts");
        }
        AccountInfo from = accounts.require(command.fromAccountId());
        AccountInfo to = accounts.require(command.toAccountId());
        requireCurrency(from, command.currency());
        requireCurrency(to, command.currency());

        PostedTransaction posted = ledger.post(JournalEntry.transfer(from.id(), to.id(), command.amount(),
                command.currency(), command.reference()));
        TransferView view = new TransferView(UUID.randomUUID(), posted.id(), from.id(), to.id(), command.amount(),
                command.currency(), command.reference(), "POSTED", null, posted.postedAt(), null);
        transfers.insert(view);
        return view;
    }

    TransferView get(UUID id) {
        return transfers.find(id).orElseThrow(() -> notFound(id));
    }

    /** Corrections are new, opposite journal transactions; the original postings are never touched. */
    TransferView reverse(UUID id) {
        return metrics.timed("reversal", () -> transactions.execute("reversal", () -> {
            TransferView original = transfers.lock(id).orElseThrow(() -> notFound(id));
            if (original.reversalTransactionId() != null) {
                throw new ApiException(ProblemType.ALREADY_REVERSED, "Transfer " + id + " was already reversed",
                        Map.of("reversalTransactionId", original.reversalTransactionId()));
            }
            PostedTransaction reversal = ledger.post(new JournalEntry(TransactionKind.REVERSAL, original.currency(),
                    List.of(new PostingLeg(original.toAccountId(), -original.amount()),
                            new PostingLeg(original.fromAccountId(), original.amount())),
                    "reversal of transfer " + id, original.journalTransactionId(), null));
            transfers.markReversed(id, reversal.id(), reversal.postedAt());
            return transfers.find(id).orElseThrow();
        }));
    }

    static void requireCurrency(AccountInfo account, String currency) {
        if (!account.currency().equals(currency)) {
            throw new ApiException(ProblemType.CURRENCY_MISMATCH,
                    "Account " + account.id() + " holds " + account.currency() + " but the request is in " + currency
                            + "; currency conversion is out of scope",
                    Map.of("accountId", account.id(), "accountCurrency", account.currency(), "requestCurrency", currency));
        }
    }

    private static ApiException notFound(UUID id) {
        return new ApiException(ProblemType.TRANSFER_NOT_FOUND, "Transfer " + id + " does not exist");
    }
}
