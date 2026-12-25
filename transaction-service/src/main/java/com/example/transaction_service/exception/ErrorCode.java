package com.example.transaction_service.exception;

import org.springframework.http.HttpStatus;

import java.net.URI;
import java.util.Locale;

/** Машиночитаемые коды ошибок: различают причины конфликтов и отсутствующие сущности. */
public enum ErrorCode {

    INSUFFICIENT_FUNDS(HttpStatus.CONFLICT, "Недостаточно средств"),
    CURRENCY_MISMATCH(HttpStatus.CONFLICT, "Валюты кошельков не совпадают"),
    TRANSACTION_NOT_CANCELLABLE(HttpStatus.CONFLICT, "Операция не может быть отменена"),
    WALLET_ALREADY_EXISTS(HttpStatus.CONFLICT, "Кошелёк этого типа уже существует"),
    WALLET_TYPE_INACTIVE(HttpStatus.CONFLICT, "Тип кошелька неактивен"),
    WALLET_NOT_ACTIVE(HttpStatus.CONFLICT, "Кошелёк неактивен"),

    WALLET_NOT_FOUND(HttpStatus.NOT_FOUND, "Кошелёк не найден"),
    RECIPIENT_NOT_FOUND(HttpStatus.NOT_FOUND, "Кошелёк получателя не найден"),
    TRANSACTION_NOT_FOUND(HttpStatus.NOT_FOUND, "Транзакция не найдена"),
    WALLET_TYPE_NOT_FOUND(HttpStatus.NOT_FOUND, "Тип кошелька не найден");

    private final HttpStatus status;
    private final String title;

    ErrorCode(HttpStatus status, String title) {
        this.status = status;
        this.title = title;
    }

    public HttpStatus status() {
        return status;
    }

    public String title() {
        return title;
    }

    public String code() {
        return name();
    }

    public URI type() {
        return URI.create(ProblemTypes.BASE + name().toLowerCase(Locale.ROOT).replace('_', '-'));
    }
}
