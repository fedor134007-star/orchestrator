package com.example.transaction_service.exception;

import java.net.URI;

/** Ресурс не найден с машиночитаемой причиной (кошелёк, получатель, транзакция, тип). */
public class NotFoundException extends RuntimeException {

    private final ErrorCode errorCode;

    public NotFoundException(ErrorCode errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    public ErrorCode getErrorCode() {
        return errorCode;
    }

    public String getCode() {
        return errorCode.code();
    }

    public URI getType() {
        return errorCode.type();
    }

    public String getTitle() {
        return errorCode.title();
    }

    public org.springframework.http.HttpStatus getStatus() {
        return errorCode.status();
    }
}
