package com.example.ledger.web;

import com.example.ledger.dto.DepositRequest;
import com.example.ledger.dto.TransactionResponse;
import com.example.ledger.service.LedgerCommandService;
import com.example.ledger.service.LedgerTransferService.DepositCommand;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/settlements")
public class SettlementController {

    private final LedgerCommandService commandService;

    public SettlementController(LedgerCommandService commandService) {
        this.commandService = commandService;
    }

    /** ROLE_ADMIN only (enforced in SecurityConfig). Debits the SETTLEMENT account, credits the wallet. */
    @PostMapping("/deposit")
    public ResponseEntity<TransactionResponse> deposit(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKeyHeader,
            @Valid @RequestBody DepositRequest request) {
        String key = IdempotencyKeys.resolve(idempotencyKeyHeader, request.idempotencyKey());
        TransactionResponse response = commandService.deposit(new DepositCommand(
                key, request.accountId(), request.amount(), request.currency(), request.description()));
        return ResponseEntity.status(response.idempotentReplay() ? HttpStatus.OK : HttpStatus.CREATED).body(response);
    }
}
