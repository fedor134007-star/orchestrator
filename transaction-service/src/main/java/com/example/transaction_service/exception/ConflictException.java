package com.example.transaction_service.exception;

import java.net.URI;

/** Конфликт состояния с машиночитаемой причиной (нехватка средств, валюта, отмена и т.п.). */
public class ConflictException extends RuntimeException {

    private final ErrorCode errorCode;

    public ConflictException(ErrorCode errorCode, String message) {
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
