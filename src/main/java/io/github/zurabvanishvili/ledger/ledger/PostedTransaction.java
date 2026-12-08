package io.github.zurabvanishvili.ledger.ledger;

import java.time.Instant;
import java.util.UUID;

public record PostedTransaction(UUID id, Instant postedAt) {
}
