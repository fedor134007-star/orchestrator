package com.example.transaction_service.exception;

/**
 * Событие платежа нельзя обработать (неверный итог, неизвестная транзакция,
 * TRANSFER): фатальная ошибка — не ретраится и уходит в DLT.
 */
public class InvalidPaymentEventException extends RuntimeException {

    public InvalidPaymentEventException(String message) {
        super(message);
    }
}
