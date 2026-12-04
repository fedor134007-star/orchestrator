package com.example.transaction_service.controller;

import com.example.transaction_service.domain.PaymentType;
import com.example.transaction_service.service.TransactionService;
import net.example.transaction.api.TransactionsApiDelegate;
import net.example.transaction.dto.TransactionConfirmRequest;
import net.example.transaction.dto.TransactionConfirmResponse;
import net.example.transaction.dto.TransactionInitRequest;
import net.example.transaction.dto.TransactionInitResponse;
import net.example.transaction.dto.TransactionStatusResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

@Component
public class TransactionApiDelegateImpl implements TransactionsApiDelegate {

    private final TransactionService transactionService;

    public TransactionApiDelegateImpl(TransactionService transactionService) {
        this.transactionService = transactionService;
    }

    @Override
    public ResponseEntity<TransactionInitResponse> initTransaction(String type,
                                                                  TransactionInitRequest transactionInitRequest) {
        return ResponseEntity.ok(transactionService.init(type, transactionInitRequest));
    }

    @Override
    public ResponseEntity<TransactionConfirmResponse> confirmTransaction(String type,
                                                                         TransactionConfirmRequest transactionConfirmRequest) {
        return ResponseEntity.ok(transactionService.confirm(type, transactionConfirmRequest));
    }

    @Override
    public ResponseEntity<TransactionStatusResponse> getTransactionStatus(String transactionId) {
        return ResponseEntity.ok(transactionService.status(UUID.fromString(transactionId)));
    }

    @Override
    public ResponseEntity<List<TransactionStatusResponse>> searchTransactions(String userUid,
                                                                              String walletUid,
                                                                              String type,
                                                                              String status,
                                                                              OffsetDateTime dateFrom,
                                                                              OffsetDateTime dateTo,
                                                                              Integer page,
                                                                              Integer size) {
        return ResponseEntity.ok(transactionService.search(
                parseUuid(userUid),
                parseUuid(walletUid),
                parsePaymentType(type),
                status == null || status.isBlank() ? null : status,
                dateFrom,
                dateTo,
                page == null ? 0 : page,
                size == null ? 20 : size));
    }

    private static UUID parseUuid(String raw) {
        return raw == null || raw.isBlank() ? null : UUID.fromString(raw);
    }

    private static PaymentType parsePaymentType(String raw) {
        return raw == null || raw.isBlank() ? null : PaymentType.valueOf(raw.toUpperCase(Locale.ROOT));
    }
}
