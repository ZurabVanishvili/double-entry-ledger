package io.github.zurabvanishvili.ledger.accounts;

/**
 * CUSTOMER accounts may never go below zero available balance (enforced by a CHECK on the balance row).
 * SYSTEM accounts (funding, settlement, fees) may go negative: their balance is the mirror of customer money.
 */
public enum AccountType {
    CUSTOMER,
    SYSTEM;

    public boolean allowsNegativeBalance() {
        return this == SYSTEM;
    }
}
