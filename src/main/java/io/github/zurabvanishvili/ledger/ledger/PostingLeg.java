package io.github.zurabvanishvili.ledger.ledger;

import java.util.UUID;

/** One side of a journal transaction: a positive amount credits (increases) the account, negative debits it. */
public record PostingLeg(UUID accountId, long amount) {
}
