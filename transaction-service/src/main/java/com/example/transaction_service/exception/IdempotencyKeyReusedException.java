package com.example.transaction_service.exception;

/** Ключ идемпотентности повторён с другим телом запроса — 409 IDEMPOTENCY_KEY_REUSED. */
public class IdempotencyKeyReusedException extends RuntimeException {

    public IdempotencyKeyReusedException(String message) {
        super(message);
    }
}
