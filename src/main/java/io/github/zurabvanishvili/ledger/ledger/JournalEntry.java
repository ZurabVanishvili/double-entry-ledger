package io.github.zurabvanishvili.ledger.ledger;

import java.util.List;
import java.util.UUID;

/**
 * A balanced set of legs to post atomically. {@code release} optionally releases a reservation (a hold) on one
 * account in the same transaction, so a capture locks every row it touches once, in the global lock order.
 */
public record JournalEntry(TransactionKind kind, String currency, List<PostingLeg> legs, String description,
        UUID reverses, Reservation release) {

    public record Reservation(UUID accountId, long amount) {
    }

    public static JournalEntry transfer(UUID from, UUID to, long amount, String currency, String description) {
        return new JournalEntry(TransactionKind.TRANSFER, currency,
                List.of(new PostingLeg(from, -amount), new PostingLeg(to, amount)), description, null, null);
    }
}
