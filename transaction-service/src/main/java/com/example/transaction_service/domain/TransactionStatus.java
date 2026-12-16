package com.example.transaction_service.domain;

/** Статус операции. */
public final class TransactionStatus {

    public static final String PENDING = "PENDING";
    public static final String COMPLETED = "COMPLETED";
    public static final String FAILED = "FAILED";
    public static final String CANCELLED = "CANCELLED";

    private TransactionStatus() {
    }
}
