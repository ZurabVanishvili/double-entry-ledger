package io.github.zurabvanishvili.ledger.accounts;

/** Published inside the opening transaction; the ledger creates the balance rows in the same transaction. */
public record AccountOpened(AccountInfo account) {
}
