package com.example.ledger.dto;

import com.example.ledger.domain.LedgerTransaction;
import com.example.ledger.domain.TransactionStatus;
import com.example.ledger.domain.TransactionType;

import java.time.Instant;
import java.util.List;

public record TransactionResponse(Long id,
                                  String idempotencyKey,
                                  TransactionType transactionType,
                                  TransactionStatus status,
                                  String currency,
                                  String description,
                                  Long reversesTransactionId,
                                  Instant createdAt,
                                  List<EntryResponse> entries,
                                  boolean idempotentReplay) {

    public static TransactionResponse from(LedgerTransaction tx, boolean idempotentReplay) {
        return new TransactionResponse(
                tx.getId(),
                tx.getIdempotencyKey(),
                tx.getTransactionType(),
                tx.getStatus(),
                tx.getCurrency(),
                tx.getDescription(),
                tx.getReversesTransactionId(),
                tx.getCreatedAt(),
                tx.getEntries().stream().map(EntryResponse::from).toList(),
                idempotentReplay);
    }
}
