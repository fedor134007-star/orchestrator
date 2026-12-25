package com.example.transaction_service.service;

import com.example.transaction_service.config.TransactionMetrics;
import com.example.transaction_service.domain.PaymentType;
import com.example.transaction_service.domain.TransactionStatus;
import com.example.transaction_service.entity.TransactionEntity;
import com.example.transaction_service.messaging.KafkaTopics;
import com.example.transaction_service.repository.TransactionRepository;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Общий защищённый переход PENDING → терминальный статус для финализации платежа
 * и отмены. Вызывается под блокировкой строки (FOR UPDATE), баланс, статус и
 * ровно одно событие transaction.status.changed фиксируются в одной транзакции.
 */
@Component
public class TransactionTerminalTransition {

    private final TransactionRepository transactions;
    private final WalletService walletService;
    private final OutboxService outbox;
    private final KafkaTopics topics;
    private final Clock clock;
    private final TransactionMetrics metrics;

    public TransactionTerminalTransition(TransactionRepository transactions,
                                         WalletService walletService,
                                         OutboxService outbox,
                                         KafkaTopics topics,
                                         Clock clock,
                                         TransactionMetrics metrics) {
        this.transactions = transactions;
        this.walletService = walletService;
        this.outbox = outbox;
        this.topics = topics;
        this.clock = clock;
        this.metrics = metrics;
    }

    /** Успешный итог платежа: депозит зачисляется нетто (сумма минус сохранённая комиссия). */
    public void finalizeSuccess(TransactionEntity transaction) {
        requirePending(transaction);
        if (transaction.getType() == PaymentType.DEPOSIT) {
            walletService.credit(transaction.getWalletUid(), transaction.getUserUid(),
                    transaction.getAmount().subtract(fee(transaction)));
        }
        persist(transaction, TransactionStatus.COMPLETED, null);
    }

    /** Неуспешный итог платежа: вывод возвращает сумму с комиссией, депозит просто закрывается. */
    public void finalizeFailed(TransactionEntity transaction, String failureReason) {
        requirePending(transaction);
        if (transaction.getType() == PaymentType.WITHDRAWAL) {
            walletService.credit(transaction.getWalletUid(), transaction.getUserUid(),
                    transaction.getAmount().add(fee(transaction)));
        }
        persist(transaction, TransactionStatus.FAILED, failureReason);
    }

    /** Отмена незавершённой операции: FAILED с причиной CANCELLED, вывод возвращает сумму с комиссией. */
    public void cancel(TransactionEntity transaction) {
        requirePending(transaction);
        if (transaction.getType() == PaymentType.WITHDRAWAL) {
            walletService.credit(transaction.getWalletUid(), transaction.getUserUid(),
                    transaction.getAmount().add(fee(transaction)));
        }
        persist(transaction, TransactionStatus.FAILED, "CANCELLED");
    }

    private void requirePending(TransactionEntity transaction) {
        if (!TransactionStatus.PENDING.equals(transaction.getStatus())) {
            throw new IllegalStateException(
                    "Операция уже в терминальном статусе: " + transaction.getStatus());
        }
    }

    private void persist(TransactionEntity transaction, String status, String failureReason) {
        transaction.setStatus(status);
        transaction.setModifiedAt(OffsetDateTime.now(clock));
        if (failureReason != null) {
            transaction.setFailureReason(failureReason);
        }
        transactions.save(transaction);
        metrics.finalized(transaction.getType(), transaction.getStatus());
        outbox.enqueue(transaction.getUid(), transaction.getUserUid(),
                topics.transactionStatusChanged(), statusChangedPayload(transaction));
    }

    private BigDecimal fee(TransactionEntity transaction) {
        return transaction.getFee() == null ? BigDecimal.ZERO : transaction.getFee();
    }

    private Map<String, Object> statusChangedPayload(TransactionEntity transaction) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("transactionId", transaction.getUid());
        payload.put("type", transaction.getType().name());
        payload.put("status", transaction.getStatus());
        payload.put("amount", transaction.getAmount());
        payload.put("timestamp", transaction.getModifiedAt());
        return payload;
    }
}
