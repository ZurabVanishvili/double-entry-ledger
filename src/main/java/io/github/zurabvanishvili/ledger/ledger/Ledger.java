package io.github.zurabvanishvili.ledger.ledger;

import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The write API of the ledger for other modules. Every method joins the caller's transaction (MANDATORY), so the
 * caller decides the transaction boundary and its retry policy (see {@code RetryingTransactions}).
 */
@Service
public class Ledger {

    private final PostingEngine engine;

    Ledger(PostingEngine engine) {
        this.engine = engine;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public PostedTransaction post(JournalEntry entry) {
        return engine.post(entry);
    }

    /** Reserves funds for a hold: available balance drops, ledger balance does not. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void reserve(UUID accountId, long amount) {
        engine.changeReservation(accountId, amount);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void release(UUID accountId, long amount) {
        engine.changeReservation(accountId, -amount);
    }
}
