package com.example.transaction_service.exception;

import java.util.Map;

/** Ошибка валидации запроса: 400 с детализацией по полям. */
public class RequestValidationException extends RuntimeException {

    private final Map<String, String> errors;

    public RequestValidationException(Map<String, String> errors) {
        super("Запрос не прошёл валидацию");
        this.errors = Map.copyOf(errors);
    }

    public Map<String, String> getErrors() {
        return errors;
    }
}
