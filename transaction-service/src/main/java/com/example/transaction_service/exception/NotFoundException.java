package com.example.transaction_service.exception;

/** Ресурс не найден (кошелёк, транзакция, тип кошелька). */
public class NotFoundException extends RuntimeException {

    public NotFoundException(String message) {
        super(message);
    }
}
