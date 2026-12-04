package com.example.transaction_service.service;

import com.example.transaction_service.domain.PaymentType;
import com.example.transaction_service.domain.TransactionStatus;
import com.example.transaction_service.entity.TransactionEntity;
import com.example.transaction_service.config.TransactionMetrics;
import com.example.transaction_service.exception.NotFoundException;
import com.example.transaction_service.messaging.PaymentResult;
import com.example.transaction_service.repository.TransactionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.OffsetDateTime;

/**
 * Идемпотентная финализация deposit/withdrawal.
 *
 * <p>Операция блокируется {@code SELECT ... FOR UPDATE}; если она уже не PENDING,
 * сообщение считается повторным и изменений не вносит. Баланс и статус меняются
 * в одной транзакции — ошибка между ними откатывает оба изменения.</p>
 */
@Service
public class PaymentFinalizationServiceImpl implements PaymentFinalizationService {

    private static final Logger log = LoggerFactory.getLogger(PaymentFinalizationService.class);

    private final TransactionRepository transactions;
    private final WalletService walletService;
    private final Clock clock;
    private final TransactionMetrics metrics;

    public PaymentFinalizationServiceImpl(TransactionRepository transactions,
                                      WalletService walletService,
                                      Clock clock,
                                      TransactionMetrics metrics) {
        this.transactions = transactions;
        this.walletService = walletService;
        this.clock = clock;
        this.metrics = metrics;
    }

    @Transactional
    public void finalize(PaymentResult result) {
        TransactionEntity transaction = transactions.findForUpdate(result.transactionId())
                .orElseThrow(() -> new NotFoundException("Транзакция не найдена: " + result.transactionId()));

        if (!TransactionStatus.PENDING.equals(transaction.getStatus())) {
            log.info("Повторное сообщение для операции {} в статусе {} — пропуск",
                    transaction.getUid(), transaction.getStatus());
            return;
        }

        OffsetDateTime now = OffsetDateTime.now(clock);
        if (transaction.getType() == PaymentType.DEPOSIT) {
            if (TransactionStatus.COMPLETED.equals(result.status())) {
                walletService.credit(transaction.getWalletUid(), transaction.getAmount());
                transaction.setStatus(TransactionStatus.COMPLETED);
            } else {
                transaction.setStatus(TransactionStatus.FAILED);
                transaction.setFailureReason(result.failureReason());
            }
        } else if (transaction.getType() == PaymentType.WITHDRAWAL) {
            if (TransactionStatus.COMPLETED.equals(result.status())) {
                transaction.setStatus(TransactionStatus.COMPLETED);
            } else {
                // Возврат списанной суммы вместе с комиссией
                walletService.credit(transaction.getWalletUid(),
                        transaction.getAmount().add(transaction.getFee()));
                transaction.setStatus(TransactionStatus.FAILED);
                transaction.setFailureReason(result.failureReason());
            }
        } else {
            log.warn("Финализация не поддерживается для типа {}", transaction.getType());
            return;
        }

        transaction.setModifiedAt(now);
        transactions.save(transaction);
        metrics.finalized(transaction.getType(), transaction.getStatus());
    }
}
