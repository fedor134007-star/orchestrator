package com.example.transaction_service.service;

import com.example.transaction_service.config.TransactionMetrics;
import com.example.transaction_service.domain.PaymentType;
import com.example.transaction_service.domain.TransactionStatus;
import com.example.transaction_service.entity.TransactionEntity;
import com.example.transaction_service.exception.InvalidPaymentEventException;
import com.example.transaction_service.messaging.PaymentResult;
import com.example.transaction_service.repository.TransactionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Идемпотентная финализация deposit/withdrawal по событию PaymentStatusUpdated.
 *
 * <p>SUCCESS → COMPLETED (депозит зачисляется нетто), FAILED → возврат (только для
 * вывода) и FAILED. Неверный итог, неизвестная транзакция и TRANSFER —
 * {@link InvalidPaymentEventException} (фатально, уходит в payment.status.updated.dlt).
 * Операция блокируется FOR UPDATE; переход выполняется через общий
 * {@link TransactionTerminalTransition}, пишущий ровно одно событие статуса.</p>
 */
@Service
public class PaymentFinalizationServiceImpl implements PaymentFinalizationService {

    private static final Logger log = LoggerFactory.getLogger(PaymentFinalizationServiceImpl.class);

    private final TransactionRepository transactions;
    private final TransactionTerminalTransition transition;
    private final TransactionMetrics metrics;

    public PaymentFinalizationServiceImpl(TransactionRepository transactions,
                                          TransactionTerminalTransition transition,
                                          TransactionMetrics metrics) {
        this.transactions = transactions;
        this.transition = transition;
        this.metrics = metrics;
    }

    @Override
    @Transactional
    public void finalize(PaymentResult result) {
        TransactionEntity transaction = transactions.findForUpdate(result.transactionId())
                .orElseThrow(() -> new InvalidPaymentEventException(
                        "Неизвестная транзакция: " + result.transactionId()));

        if (isTransfer(transaction.getType())) {
            throw new InvalidPaymentEventException(
                    "Перевод завершается синхронно, событие недопустимо: " + transaction.getUid());
        }

        if (!TransactionStatus.PENDING.equals(transaction.getStatus())) {
            if (isOpposite(transaction.getStatus(), result.status())) {
                log.error("Противоположный итог для завершённой операции {}: было {}, пришло {}",
                        transaction.getUid(), transaction.getStatus(), result.status());
                metrics.eventSkipped("conflict");
            } else {
                log.info("Повторное сообщение для операции {} в статусе {} — пропуск",
                        transaction.getUid(), transaction.getStatus());
                metrics.eventSkipped("duplicate");
            }
            return;
        }

        if ("SUCCESS".equals(result.status())) {
            transition.finalizeSuccess(transaction);
        } else if ("FAILED".equals(result.status())) {
            transition.finalizeFailed(transaction, result.failureReason());
        } else {
            throw new InvalidPaymentEventException("Недопустимый итог платежа: " + result.status());
        }
    }

    private boolean isTransfer(PaymentType type) {
        return type == PaymentType.TRANSFER
                || type == PaymentType.TRANSFER_OUT
                || type == PaymentType.TRANSFER_IN;
    }

    private boolean isOpposite(String current, String incoming) {
        return (TransactionStatus.COMPLETED.equals(current) && "FAILED".equals(incoming))
                || (TransactionStatus.FAILED.equals(current) && "SUCCESS".equals(incoming));
    }
}
