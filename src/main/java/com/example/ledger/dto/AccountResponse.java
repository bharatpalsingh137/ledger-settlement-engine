package com.example.ledger.dto;

import com.example.ledger.domain.AccountStatus;
import com.example.ledger.domain.AccountType;
import com.example.ledger.domain.LedgerAccount;

import java.math.BigDecimal;
import java.time.Instant;

public record AccountResponse(Long id,
                              String accountCode,
                              Long ownerId,
                              String ownerUsername,
                              AccountType accountType,
                              String currency,
                              AccountStatus status,
                              BigDecimal balance,
                              Instant createdAt,
                              Instant updatedAt) {

    public static AccountResponse from(LedgerAccount a) {
        return new AccountResponse(
                a.getId(),
                a.getAccountCode(),
                a.getOwner() == null ? null : a.getOwner().getId(),
                a.getOwner() == null ? null : a.getOwner().getUsername(),
                a.getAccountType(),
                a.getCurrency(),
                a.getStatus(),
                a.getBalance(),
                a.getCreatedAt(),
                a.getUpdatedAt());
    }
}
