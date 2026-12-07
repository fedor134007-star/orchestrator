package com.example.transaction_service.service;

import com.example.transaction_service.domain.PaymentType;
import net.example.transaction.dto.TransactionConfirmRequest;
import net.example.transaction.dto.TransactionConfirmResponse;
import net.example.transaction.dto.TransactionInitRequest;
import net.example.transaction.dto.TransactionInitResponse;
import net.example.transaction.dto.TransactionStatusResponse;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** Контракт сервиса транзакций: init / confirm / status / search. */
public interface TransactionService {

    /** Расчёт условий без записи в БД. */
    TransactionInitResponse init(String type, TransactionInitRequest request);

    /** Создание операции; идемпотентно по idempotencyKey. */
    TransactionConfirmResponse confirm(String type, TransactionConfirmRequest request);

    TransactionStatusResponse status(UUID transactionId);

    List<TransactionStatusResponse> search(UUID userUid, UUID walletUid, PaymentType type, String status,
                                           OffsetDateTime dateFrom, OffsetDateTime dateTo, int page, int size);
}
