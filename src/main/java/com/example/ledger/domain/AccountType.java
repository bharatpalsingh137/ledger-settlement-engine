package com.example.ledger.domain;

public enum AccountType {
    ASSET,
    LIABILITY,
    WALLET,
    REVENUE,
    EXPENSE,
    SETTLEMENT;

    /** WALLET and ASSET accounts may never hold a negative balance. */
    public boolean isBalanceProtected() {
        return this == WALLET || this == ASSET;
    }
}
