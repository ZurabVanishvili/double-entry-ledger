package io.github.zurabvanishvili.ledger.idempotency;

/** The response recorded for a completed key, replayed byte for byte. */
public record StoredResponse(int status, String body) {
}
