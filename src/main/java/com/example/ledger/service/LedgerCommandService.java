package com.example.ledger.service;

import com.example.ledger.dto.TransactionResponse;
import com.example.ledger.service.LedgerTransferService.DepositCommand;
import com.example.ledger.service.LedgerTransferService.ReversalCommand;
import com.example.ledger.service.LedgerTransferService.TransferCommand;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.util.function.Supplier;

/**
 * Retry wrapper around {@link LedgerTransferService}. It is deliberately NOT transactional: every attempt runs in a
 * brand-new SERIALIZABLE transaction, which is what makes retrying after a serialization failure legal.
 * A retried request with the same idempotency key resolves to the already-committed transaction.
 */
@Service
public class LedgerCommandService {

    private static final Logger log = LoggerFactory.getLogger(LedgerCommandService.class);

    private final LedgerTransferService ledger;
    private final int maxAttempts;

    public LedgerCommandService(LedgerTransferService ledger,
                                @Value("${ledger.retry.max-attempts:3}") int maxAttempts) {
        this.ledger = ledger;
        this.maxAttempts = Math.max(1, maxAttempts);
    }

    public TransactionResponse transfer(TransferCommand command) {
        return withRetry("transfer", () -> ledger.transfer(command));
    }

    public TransactionResponse deposit(DepositCommand command) {
        return withRetry("deposit", () -> ledger.deposit(command));
    }

    public TransactionResponse reverse(ReversalCommand command) {
        return withRetry("reverse", () -> ledger.reverse(command));
    }

    private TransactionResponse withRetry(String operation, Supplier<TransactionResponse> action) {
        int attempt = 0;
        while (true) {
            try {
                return action.get();
            } catch (ConcurrencyFailureException | DataIntegrityViolationException ex) {
                attempt++;
                if (attempt >= maxAttempts) {
                    log.warn("Ledger {} failed after {} attempts: {}", operation, attempt, ex.getMessage());
                    throw ex;
                }
                log.debug("Ledger {} attempt {} hit {}; retrying", operation, attempt, ex.getClass().getSimpleName());
                backoff(attempt);
            }
        }
    }

    private static void backoff(int attempt) {
        try {
            Thread.sleep(20L * attempt + (long) (Math.random() * 30));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while retrying ledger operation", ie);
        }
    }
}
