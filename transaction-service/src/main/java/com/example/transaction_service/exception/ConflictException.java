package com.example.transaction_service.exception;

/** Конфликт состояния: недостаточно средств, неактивный кошелёк, недопустимая операция. */
public class ConflictException extends RuntimeException {

    public ConflictException(String message) {
        super(message);
    }
}
