package com.example.ledger.dto;

public record AuthResponse(String token, String tokenType, long expiresInSeconds, UserInfo user) {
}
