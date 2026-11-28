package com.example.ledger.dto;

import com.example.ledger.domain.EntrySide;
import com.example.ledger.domain.LedgerEntry;

import java.math.BigDecimal;
import java.time.Instant;

public record EntryResponse(Long id,
                            Long transactionId,
                            Long accountId,
                            String accountCode,
                            EntrySide entrySide,
                            BigDecimal amount,
                            BigDecimal runningBalanceAfter,
                            Instant createdAt) {

    public static EntryResponse from(LedgerEntry e) {
        return new EntryResponse(
                e.getId(),
                e.getTransaction().getId(),
                e.getAccount().getId(),
                e.getAccount().getAccountCode(),
                e.getEntrySide(),
                e.getAmount(),
                e.getRunningBalanceAfter(),
                e.getCreatedAt());
    }
}
