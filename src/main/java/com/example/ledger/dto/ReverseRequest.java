package com.example.ledger.dto;

import jakarta.validation.constraints.Size;

public record ReverseRequest(@Size(max = 300) String reason, @Size(max = 100) String idempotencyKey) {
}
