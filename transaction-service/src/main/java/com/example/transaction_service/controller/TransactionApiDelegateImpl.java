package com.example.transaction_service.controller;

import com.example.transaction_service.domain.PaymentType;
import com.example.transaction_service.security.UserContext;
import com.example.transaction_service.service.TransactionService;
import net.example.transaction.api.TransactionsApiDelegate;
import net.example.transaction.dto.TransactionConfirmRequest;
import net.example.transaction.dto.TransactionConfirmResponse;
import net.example.transaction.dto.TransactionInitRequest;
import net.example.transaction.dto.TransactionInitResponse;
import net.example.transaction.dto.TransactionSearchResponse;
import net.example.transaction.dto.TransactionStatusResponse;
import org.springframework.http.HttpStatus;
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
        return ResponseEntity.ok(transactionService.init(type, transactionInitRequest, requireUser()));
    }

    @Override
    public ResponseEntity<TransactionConfirmResponse> confirmTransaction(String type,
                                                                         TransactionConfirmRequest transactionConfirmRequest) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(transactionService.confirm(type, transactionConfirmRequest, requireUser()));
    }

    @Override
    public ResponseEntity<TransactionStatusResponse> getTransactionStatus(String transactionId) {
        return ResponseEntity.ok(transactionService.status(UUID.fromString(transactionId), requireUser()));
    }

    @Override
    public ResponseEntity<TransactionSearchResponse> searchTransactions(String userUid,
                                                                        String walletUid,
                                                                        String type,
                                                                        String status,
                                                                        OffsetDateTime dateFrom,
                                                                        OffsetDateTime dateTo,
                                                                        Integer page,
                                                                        Integer size) {
        UUID owner = requireUser();
        UUID wallet = parseUuid(walletUid);
        PaymentType paymentType = parsePaymentType(type);
        String statusFilter = status == null || status.isBlank() ? null : status;
        // Владелец — из заголовка X-User-Uid: чужие транзакции не видны.
        TransactionSearchResponse response = new TransactionSearchResponse();
        response.setItems(transactionService.search(
                owner, wallet, paymentType, statusFilter, dateFrom, dateTo,
                page == null ? 0 : page, size == null ? 20 : size));
        response.setTotalItems(Math.toIntExact(transactionService.count(
                owner, wallet, paymentType, statusFilter, dateFrom, dateTo)));
        return ResponseEntity.ok(response);
    }

    @Override
    public ResponseEntity<TransactionStatusResponse> cancelTransaction(UUID transactionId) {
        return ResponseEntity.ok(transactionService.cancel(transactionId, requireUser()));
    }

    private static UUID requireUser() {
        UUID userUid = UserContext.get();
        if (userUid == null) {
            throw new IllegalStateException("X-User-Uid не обработан фильтром");
        }
        return userUid;
    }

    private static UUID parseUuid(String raw) {
        return raw == null || raw.isBlank() ? null : UUID.fromString(raw);
    }

    private static PaymentType parsePaymentType(String raw) {
        return raw == null || raw.isBlank() ? null : PaymentType.valueOf(raw.toUpperCase(Locale.ROOT));
    }
}
