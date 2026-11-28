package com.example.ledger.dto;

import com.example.ledger.domain.AccountType;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * ROLE_USER: only {@code currency} is honoured (a WALLET owned by the caller is created).
 * ROLE_ADMIN: may also supply {@code accountCode}, {@code accountType} and {@code ownerId}.
 */
public record CreateAccountRequest(
        @Pattern(regexp = "[A-Za-z0-9_.-]{3,80}", message = "must be 3-80 characters: letters, digits, '_', '.', '-'")
        String accountCode,
        AccountType accountType,
        @NotBlank @Size(min = 3, max = 3) String currency,
        Long ownerId) {
}
