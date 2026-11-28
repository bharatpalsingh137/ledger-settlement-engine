package com.example.ledger.repository;

import com.example.ledger.domain.EntrySide;

import java.math.BigDecimal;

/** SUM(amount) of one side (DEBIT or CREDIT) of one account's entries. */
public record AccountSideTotal(Long accountId, EntrySide entrySide, BigDecimal total) {
}
