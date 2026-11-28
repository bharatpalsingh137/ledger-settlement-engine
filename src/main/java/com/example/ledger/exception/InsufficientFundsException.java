package com.example.ledger.exception;

import java.math.BigDecimal;

public class InsufficientFundsException extends RuntimeException {

    public InsufficientFundsException(String message) {
        super(message);
    }

    public InsufficientFundsException(Long accountId, BigDecimal available, BigDecimal required) {
        super("Insufficient funds in account " + accountId + ": available " + available.toPlainString()
                + ", required " + required.toPlainString());
    }
}
