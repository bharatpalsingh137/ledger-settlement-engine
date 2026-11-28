package com.example.ledger.web;

import com.example.ledger.exception.InvalidTransferException;

/** Resolves the idempotency key from the {@code Idempotency-Key} header and/or the request body field. */
public final class IdempotencyKeys {

    private static final String PATTERN = "[A-Za-z0-9_.:\\-]{8,100}";

    private IdempotencyKeys() {
    }

    public static String resolve(String headerValue, String bodyValue) {
        String header = blankToNull(headerValue);
        String body = blankToNull(bodyValue);
        if (header != null && body != null && !header.equals(body)) {
            throw new InvalidTransferException("Idempotency-Key header and idempotencyKey field must match");
        }
        String key = header != null ? header : body;
        if (key == null) {
            throw new InvalidTransferException("An Idempotency-Key header (or idempotencyKey field) is required");
        }
        if (!key.matches(PATTERN)) {
            throw new InvalidTransferException(
                    "Idempotency key must be 8-100 characters: letters, digits, '_', '.', ':' or '-'");
        }
        return key;
    }

    /** Optional variant used by reversals (a deterministic default is applied when absent). */
    public static String resolveOptional(String headerValue, String bodyValue) {
        if (blankToNull(headerValue) == null && blankToNull(bodyValue) == null) {
            return null;
        }
        return resolve(headerValue, bodyValue);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
