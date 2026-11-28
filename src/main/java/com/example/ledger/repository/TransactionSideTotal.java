package com.example.ledger.repository;

import com.example.ledger.domain.EntrySide;

import java.math.BigDecimal;

/** SUM(amount) of one side (DEBIT or CREDIT) of one ledger transaction. */
public record TransactionSideTotal(Long transactionId, String currency, EntrySide entrySide, BigDecimal total) {
}
