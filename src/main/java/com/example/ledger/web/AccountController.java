package com.example.ledger.web;

import com.example.ledger.dto.AccountResponse;
import com.example.ledger.dto.CreateAccountRequest;
import com.example.ledger.dto.EntryResponse;
import com.example.ledger.dto.PageResponse;
import com.example.ledger.security.UserPrincipal;
import com.example.ledger.service.AccountService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/accounts")
public class AccountController {

    private final AccountService accountService;

    public AccountController(AccountService accountService) {
        this.accountService = accountService;
    }

    @PostMapping
    public ResponseEntity<AccountResponse> create(@AuthenticationPrincipal UserPrincipal principal,
                                                  @Valid @RequestBody CreateAccountRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(accountService.create(principal, request));
    }

    @GetMapping
    public List<AccountResponse> list(@AuthenticationPrincipal UserPrincipal principal) {
        return accountService.list(principal);
    }

    @GetMapping("/{id}")
    public AccountResponse get(@AuthenticationPrincipal UserPrincipal principal, @PathVariable Long id) {
        return accountService.get(principal, id);
    }

    @GetMapping("/{id}/entries")
    public PageResponse<EntryResponse> entries(@AuthenticationPrincipal UserPrincipal principal,
                                               @PathVariable Long id,
                                               @RequestParam(defaultValue = "0") int page,
                                               @RequestParam(defaultValue = "20") int size) {
        return accountService.entries(principal, id, page, size);
    }
}
