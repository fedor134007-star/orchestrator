package com.example.transaction_service.domain;

/** Тип транзакции. Значения совпадают с CHECK-ограничением таблицы transactions. */
public enum PaymentType {
    DEPOSIT,
    WITHDRAWAL,
    TRANSFER,
    TRANSFER_OUT,
    TRANSFER_IN;
}
