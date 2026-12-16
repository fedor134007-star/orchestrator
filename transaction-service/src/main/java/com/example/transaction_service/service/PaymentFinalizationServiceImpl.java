package com.example.transaction_service.service;

import com.example.transaction_service.config.TransactionMetrics;
import com.example.transaction_service.domain.PaymentType;
import com.example.transaction_service.domain.TransactionStatus;
import com.example.transaction_service.entity.TransactionEntity;
import com.example.transaction_service.exception.InvalidPaymentEventException;
import com.example.transaction_service.messaging.KafkaTopics;
import com.example.transaction_service.messaging.PaymentResult;
import com.example.transaction_service.repository.TransactionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Идемпотентная финализация deposit/withdrawal по событию PaymentStatusUpdated.
 *
 * <p>SUCCESS → COMPLETED, FAILED → возврат (только для вывода) и FAILED.
 * Неверный итог, неизвестная транзакция и TRANSFER — {@link InvalidPaymentEventException}
 * (фатально, уходит в payment.status.updated.dlt). Операция блокируется FOR UPDATE;
 * баланс, статус и исходящее событие transaction.status.changed фиксируются
 * в одной транзакции БД.</p>
 */
@Service
public class PaymentFinalizationServiceImpl implements PaymentFinalizationService {

    private static final Logger log = LoggerFactory.getLogger(PaymentFinalizationServiceImpl.class);

    private final TransactionRepository transactions;
    private final WalletService walletService;
    private final OutboxService outbox;
    private final KafkaTopics topics;
    private final Clock clock;
    private final TransactionMetrics metrics;

    public PaymentFinalizationServiceImpl(TransactionRepository transactions,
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

    @Override
    @Transactional
    public void finalize(PaymentResult result) {
        TransactionEntity transaction = transactions.findForUpdate(result.transactionId())
                .orElseThrow(() -> new InvalidPaymentEventException(
                        "Неизвестная транзакция: " + result.transactionId()));

        if (transaction.getType() == PaymentType.TRANSFER
                || transaction.getType() == PaymentType.TRANSFER_OUT
                || transaction.getType() == PaymentType.TRANSFER_IN) {
            throw new InvalidPaymentEventException(
                    "Перевод завершается синхронно, событие недопустимо: " + transaction.getUid());
        }

        if (!TransactionStatus.PENDING.equals(transaction.getStatus())) {
            if (isOpposite(transaction.getStatus(), result.status())) {
                log.error("Противоположный итог для завершённой операции {}: было {}, пришло {}",
                        transaction.getUid(), transaction.getStatus(), result.status());
            } else {
                log.info("Повторное сообщение для операции {} в статусе {} — пропуск",
                        transaction.getUid(), transaction.getStatus());
            }
            return;
        }

        OffsetDateTime now = OffsetDateTime.now(clock);
        if ("SUCCESS".equals(result.status())) {
            if (transaction.getType() == PaymentType.DEPOSIT) {
                walletService.credit(transaction.getWalletUid(), transaction.getAmount());
            }
            transaction.setStatus(TransactionStatus.COMPLETED);
        } else if ("FAILED".equals(result.status())) {
            // Возврат списанной суммы вместе с комиссией — только для вывода.
            if (transaction.getType() == PaymentType.WITHDRAWAL) {
                walletService.credit(transaction.getWalletUid(),
                        transaction.getAmount().add(transaction.getFee()));
            }
            transaction.setStatus(TransactionStatus.FAILED);
            transaction.setFailureReason(result.failureReason());
        } else {
            throw new InvalidPaymentEventException("Недопустимый итог платежа: " + result.status());
        }

        transaction.setModifiedAt(now);
        transactions.save(transaction);
        metrics.finalized(transaction.getType(), transaction.getStatus());

        // Исходящее событие — в той же транзакции БД, что и баланс со статусом.
        outbox.enqueue(transaction.getUid(), transaction.getUserUid(), topics.transactionStatusChanged(),
                statusChangedPayload(transaction));
    }

    private boolean isOpposite(String current, String incoming) {
        return (TransactionStatus.COMPLETED.equals(current) && "FAILED".equals(incoming))
                || (TransactionStatus.FAILED.equals(current) && "SUCCESS".equals(incoming));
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
