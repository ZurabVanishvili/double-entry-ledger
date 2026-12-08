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

/**
 * Authorise reserves funds on the payer (available balance drops, ledger balance does not). Capture posts the
 * captured amount and releases the whole reservation in one journal transaction; void and expiry only release.
 * Every path locks the hold row first and balance rows second, so hold operations cannot deadlock each other.
 */
@Service
class HoldService {

    static final String SCOPE = "POST /holds";

    private final AccountCatalog accounts;
    private final Ledger ledger;
    private final HoldRepository holds;
    private final RetryingTransactions transactions;
    private final IdempotentExecutor idempotency;
    private final OperationMetrics metrics;

    HoldService(AccountCatalog accounts, Ledger ledger, HoldRepository holds, RetryingTransactions transactions,
            IdempotentExecutor idempotency, OperationMetrics metrics) {
        this.accounts = accounts;
        this.ledger = ledger;
        this.holds = holds;
        this.transactions = transactions;
        this.idempotency = idempotency;
        this.metrics = metrics;
    }

    record AuthoriseCommand(UUID payerAccountId, UUID payeeAccountId, long amount, String currency,
            long expiresInSeconds) {
    }

    IdempotentExecutor.Result authorise(String idempotencyKey, AuthoriseCommand command) {
        IdempotentExecutor.requireValidKey(idempotencyKey);
        return metrics.timed("hold_authorise", () -> transactions.execute("hold_authorise",
                () -> idempotency.execute(SCOPE, idempotencyKey, command, 201, () -> doAuthorise(command))));
    }

    private HoldView doAuthorise(AuthoriseCommand command) {
        if (command.payerAccountId().equals(command.payeeAccountId())) {
            throw new ApiException(ProblemType.SAME_ACCOUNT, "Payer and payee must be different accounts");
        }
        AccountInfo payer = accounts.require(command.payerAccountId());
        AccountInfo payee = accounts.require(command.payeeAccountId());
        TransferService.requireCurrency(payer, command.currency());
        TransferService.requireCurrency(payee, command.currency());
        if (payer.hot()) {
            throw new ApiException(ProblemType.HOT_ACCOUNT_HOLD_NOT_SUPPORTED,
                    "Account " + payer.id() + " is sharded; holds reserve funds on a single balance row");
        }
        ledger.reserve(payer.id(), command.amount());
        return holds.insert(UUID.randomUUID(), payer.id(), payee.id(), command.amount(), command.currency(),
                command.expiresInSeconds());
    }

    HoldView get(UUID id) {
        return holds.find(id).orElseThrow(() -> notFound(id));
    }

    /** Captures {@code amount} (or the full hold when null); the rest of the reservation is released. */
    HoldView capture(UUID id, Long amount) {
        return metrics.timed("hold_capture", () -> transactions.execute("hold_capture", () -> {
            HoldView hold = lockActive(id);
            if (holds.isExpired(id)) {
                throw new ApiException(ProblemType.HOLD_EXPIRED, "Hold " + id + " expired at " + hold.expiresAt());
            }
            long captured = amount == null ? hold.amount() : amount;
            if (captured > hold.amount()) {
                throw new ApiException(ProblemType.CAPTURE_EXCEEDS_HOLD,
                        "Cannot capture " + captured + " from a hold of " + hold.amount(),
                        Map.of("heldAmount", hold.amount(), "requested", captured));
            }
            PostedTransaction posted = ledger.post(new JournalEntry(TransactionKind.HOLD_CAPTURE, hold.currency(),
                    List.of(new PostingLeg(hold.payerAccountId(), -captured),
                            new PostingLeg(hold.payeeAccountId(), captured)),
                    "capture of hold " + id, null, new JournalEntry.Reservation(hold.payerAccountId(), hold.amount())));
            holds.close(id, "CAPTURED", captured, posted.id());
            return holds.find(id).orElseThrow();
        }));
    }

    HoldView voidHold(UUID id) {
        return metrics.timed("hold_void", () -> transactions.execute("hold_void", () -> {
            HoldView hold = lockActive(id);
            ledger.release(hold.payerAccountId(), hold.amount());
            holds.close(id, "VOIDED", null, null);
            return holds.find(id).orElseThrow();
        }));
    }

    private HoldView lockActive(UUID id) {
        HoldView hold = holds.lock(id).orElseThrow(() -> notFound(id));
        if (!hold.status().equals("ACTIVE")) {
            throw new ApiException(ProblemType.HOLD_NOT_ACTIVE, "Hold " + id + " is " + hold.status(),
                    Map.of("status", hold.status()));
        }
        return hold;
    }

    private static ApiException notFound(UUID id) {
        return new ApiException(ProblemType.HOLD_NOT_FOUND, "Hold " + id + " does not exist");
    }
}
