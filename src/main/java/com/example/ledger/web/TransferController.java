package com.example.ledger.web;

import com.example.ledger.dto.ReverseRequest;
import com.example.ledger.dto.TransactionResponse;
import com.example.ledger.dto.TransferRequest;
import com.example.ledger.security.UserPrincipal;
import com.example.ledger.service.AccountService;
import com.example.ledger.service.LedgerCommandService;
import com.example.ledger.service.LedgerTransferService.ReversalCommand;
import com.example.ledger.service.LedgerTransferService.TransferCommand;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/transfers")
public class TransferController {

    private final LedgerCommandService commandService;
    private final AccountService accountService;

    public TransferController(LedgerCommandService commandService, AccountService accountService) {
        this.commandService = commandService;
        this.accountService = accountService;
    }

    /** 201 for a newly posted transfer, 200 when an existing transaction is returned for a repeated key. */
    @PostMapping
    public ResponseEntity<TransactionResponse> transfer(
            @AuthenticationPrincipal UserPrincipal principal,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKeyHeader,
            @Valid @RequestBody TransferRequest request) {
        String key = IdempotencyKeys.resolve(idempotencyKeyHeader, request.idempotencyKey());
        accountService.assertCanTransferFrom(principal, request.sourceAccountId());
        TransactionResponse response = commandService.transfer(new TransferCommand(
                key, request.sourceAccountId(), request.destinationAccountId(), request.amount(),
                request.currency(), request.description()));
        return ResponseEntity.status(response.idempotentReplay() ? HttpStatus.OK : HttpStatus.CREATED).body(response);
    }

    @PostMapping("/{id}/reverse")
    public ResponseEntity<TransactionResponse> reverse(
            @PathVariable Long id,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKeyHeader,
            @Valid @RequestBody(required = false) ReverseRequest request) {
        String bodyKey = request == null ? null : request.idempotencyKey();
        String reason = request == null ? null : request.reason();
        String key = IdempotencyKeys.resolveOptional(idempotencyKeyHeader, bodyKey);
        TransactionResponse response = commandService.reverse(new ReversalCommand(id, key, reason));
        return ResponseEntity.status(response.idempotentReplay() ? HttpStatus.OK : HttpStatus.CREATED).body(response);
    }
}
