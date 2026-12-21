package com.example.transaction_service.service;

import com.example.transaction_service.config.TransactionMetrics;
import com.example.transaction_service.domain.PaymentType;
import com.example.transaction_service.domain.TransactionStatus;
import com.example.transaction_service.entity.TransactionEntity;
import com.example.transaction_service.entity.WalletEntity;
import com.example.transaction_service.exception.ConflictException;
import com.example.transaction_service.exception.ErrorCode;
import com.example.transaction_service.exception.NotFoundException;
import com.example.transaction_service.repository.TransactionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

/**
 * Восстановление переводов: перевод фиксируется двумя ногами (TRANSFER_OUT +
 * TRANSFER_IN), создаваемыми PENDING и завершаемыми в конце успешной операции.
 *
 * <p>Джоб доводит незавершённый перевод до конца, а не сразу возвращает деньги:</p>
 * <ul>
 *   <li>OUT PENDING, IN уже есть (зачисление прошло) — обе ноги переводятся в COMPLETED,
 *       баланс не меняется;</li>
 *   <li>OUT PENDING, IN нет — зачисление на кошелёк получателя выполняется один раз
 *       (создаётся TRANSFER_IN) и обе ноги становятся COMPLETED;</li>
 *   <li>возврат списанного — только при окончательном отказе (кошелёк получателя
 *       не найден/неактивен), тогда OUT становится FAILED.</li>
 * </ul>
 *
 * <p>Каждая нога обрабатывается в отдельной транзакции под блокировкой строки
 * (FOR UPDATE) с повторной проверкой статуса: повторный и параллельный запуск
 * не меняют баланс дважды, временный сбой БД оставляет перевод PENDING до следующей попытки.</p>
 */
@Component
public class TransferRecoveryJob {

    private static final Logger log = LoggerFactory.getLogger(TransferRecoveryJob.class);

    private final TransactionRepository transactions;
    private final WalletService walletService;
    private final TransactionTemplate transactionTemplate;
    private final TransactionMetrics metrics;
    private final Clock clock;

    public TransferRecoveryJob(TransactionRepository transactions,
                               WalletService walletService,
                               TransactionTemplate transactionTemplate,
                               TransactionMetrics metrics,
                               Clock clock) {
        this.transactions = transactions;
        this.walletService = walletService;
        this.transactionTemplate = transactionTemplate;
        this.metrics = metrics;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${app.transfer-recovery.delay-ms:30000}",
            initialDelayString = "${app.transfer-recovery.initial-delay-ms:60000}")
    public void recover() {
        recoverPendingOutLegs();
        recoverPendingInLegs();
    }

    private void recoverPendingOutLegs() {
        for (TransactionEntity candidate :
                transactions.findByTypeAndStatus(PaymentType.TRANSFER_OUT, TransactionStatus.PENDING)) {
            try {
                transactionTemplate.executeWithoutResult(status -> recoverOutLeg(candidate.getUid()));
            } catch (Exception ex) {
                // Транзиентная ошибка (БД/сеть): транзакция откатилась, нога остаётся PENDING
                // до следующего запуска; деньги не возвращаем.
                log.warn("TRANSFER_RECOVERY: не удалось обработать TRANSFER_OUT {}: {}",
                        candidate.getUid(), ex.getMessage());
            }
        }
    }

    private void recoverPendingInLegs() {
        for (TransactionEntity candidate :
                transactions.findByTypeAndStatus(PaymentType.TRANSFER_IN, TransactionStatus.PENDING)) {
            try {
                transactionTemplate.executeWithoutResult(status ->
                        recoverInLeg(candidate.getUid(), candidate.getGroupUid()));
            } catch (Exception ex) {
                log.warn("TRANSFER_RECOVERY: не удалось обработать TRANSFER_IN {}: {}",
                        candidate.getUid(), ex.getMessage());
            }
        }
    }

    /** OUT PENDING: либо завершаем уже зачисленный перевод (пара есть), либо доводим зачисление. */
    private void recoverOutLeg(UUID uid) {
        TransactionEntity outLeg = transactions.findForUpdate(uid).orElse(null);
        if (outLeg == null || !TransactionStatus.PENDING.equals(outLeg.getStatus())
                || outLeg.getGroupUid() == null) {
            return;
        }

        Optional<TransactionEntity> counterpart = transactions
                .findByGroupUidAndType(outLeg.getGroupUid(), PaymentType.TRANSFER_IN);

        if (counterpart.isPresent()) {
            completePair(outLeg, counterpart.get());
            return;
        }

        // Пары нет: зачисление ещё не выполнено — доводим его до конца один раз.
        if (outLeg.getTargetWalletUid() == null) {
            refundOutLeg(outLeg, "TRANSFER_RECOVERY: не указан кошелёк получателя");
            return;
        }

        WalletEntity target;
        try {
            target = walletService.require(outLeg.getTargetWalletUid());
        } catch (NotFoundException notFound) {
            refundOutLeg(outLeg, "TRANSFER_RECOVERY: кошелёк получателя не найден");
            return;
        }

        try {
            walletService.credit(target.getUid(), outLeg.getAmount());
        } catch (ConflictException conflict) {
            // Неактивный/непригодный кошелёк получателя — окончательный отказ, возвращаем источнику.
            if (conflict.getErrorCode() == ErrorCode.WALLET_NOT_ACTIVE) {
                refundOutLeg(outLeg, "TRANSFER_RECOVERY: кошелёк получателя неактивен");
                return;
            }
            throw conflict;
        }

        OffsetDateTime now = OffsetDateTime.now(clock);
        TransactionEntity inLeg = new TransactionEntity();
        inLeg.setUid(UUID.randomUUID());
        inLeg.setCreatedAt(now);
        inLeg.setModifiedAt(now);
        inLeg.setUserUid(target.getUserUid());
        inLeg.setWalletUid(target.getUid());
        inLeg.setAmount(outLeg.getAmount());
        inLeg.setFee(BigDecimal.ZERO);
        inLeg.setType(PaymentType.TRANSFER_IN);
        inLeg.setStatus(TransactionStatus.COMPLETED);
        inLeg.setGroupUid(outLeg.getGroupUid());
        transactions.saveAndFlush(inLeg);

        outLeg.setStatus(TransactionStatus.COMPLETED);
        outLeg.setModifiedAt(now);
        transactions.save(outLeg);
        metrics.transferRecovered(PaymentType.TRANSFER_OUT);
        log.info("TRANSFER_RECOVERY: перевод {} доведён — зачисление выполнено, обе ноги COMPLETED",
                outLeg.getGroupUid());
    }

    /** Пара существует: зачисление уже прошло — завершаем обе ноги без движения баланса. */
    private void completePair(TransactionEntity outLeg, TransactionEntity candidateInLeg) {
        TransactionEntity inLeg = transactions.findForUpdate(candidateInLeg.getUid()).orElse(null);
        if (inLeg == null || TransactionStatus.FAILED.equals(inLeg.getStatus())) {
            log.error("TRANSFER_RECOVERY: пара {} в неожиданном статусе — требуется ручной разбор",
                    candidateInLeg.getUid());
            return;
        }
        if (TransactionStatus.COMPLETED.equals(outLeg.getStatus())
                && TransactionStatus.COMPLETED.equals(inLeg.getStatus())) {
            return;
        }
        OffsetDateTime now = OffsetDateTime.now(clock);
        if (TransactionStatus.PENDING.equals(inLeg.getStatus())) {
            inLeg.setStatus(TransactionStatus.COMPLETED);
            inLeg.setModifiedAt(now);
            transactions.save(inLeg);
        }
        outLeg.setStatus(TransactionStatus.COMPLETED);
        outLeg.setModifiedAt(now);
        transactions.save(outLeg);
        metrics.transferRecovered(PaymentType.TRANSFER_OUT);
        log.warn("TRANSFER_RECOVERY: перевод {} был зачислен, но OUT оставался PENDING — обе ноги COMPLETED",
                outLeg.getGroupUid());
    }

    /**
     * Окончательный отказ: возвращаем источнику сумму вместе с комиссией и помечаем
     * OUT FAILED. Вызывается только когда зачисление невозможно в принципе.
     */
    private void refundOutLeg(TransactionEntity outLeg, String reason) {
        log.error("TRANSFER_RECOVERY: окончательный отказ по {} — возврат источнику: {}",
                outLeg.getUid(), reason);
        walletService.credit(outLeg.getWalletUid(), outLeg.getAmount().add(fee(outLeg)));
        outLeg.setStatus(TransactionStatus.FAILED);
        outLeg.setFailureReason(reason);
        outLeg.setModifiedAt(OffsetDateTime.now(clock));
        transactions.save(outLeg);
        metrics.transferRecovered(PaymentType.TRANSFER_OUT);
    }

    /**
     * PENDING TRANSFER_IN: если OUT ещё PENDING — обрабатываем пару через recoverOutLeg
     * (единый порядок блокировок), если OUT уже COMPLETED — просто завершаем IN.
     * IN без OUT не откатывается автоматически (деньги не списываем).
     */
    private void recoverInLeg(UUID inLegUid, UUID groupUid) {
        if (groupUid == null) {
            return;
        }
        TransactionEntity outLeg = transactions.findByGroupUidAndType(groupUid, PaymentType.TRANSFER_OUT)
                .orElse(null);
        if (outLeg == null) {
            log.error("TRANSFER_RECOVERY: TRANSFER_IN {} без TRANSFER_OUT — пропуск, требуется ручной разбор",
                    inLegUid);
            return;
        }
        if (TransactionStatus.PENDING.equals(outLeg.getStatus())) {
            recoverOutLeg(outLeg.getUid());
            return;
        }
        if (!TransactionStatus.COMPLETED.equals(outLeg.getStatus())) {
            return;
        }
        TransactionEntity inLeg = transactions.findForUpdate(inLegUid).orElse(null);
        if (inLeg == null || !TransactionStatus.PENDING.equals(inLeg.getStatus())) {
            return;
        }
        inLeg.setStatus(TransactionStatus.COMPLETED);
        inLeg.setModifiedAt(OffsetDateTime.now(clock));
        transactions.save(inLeg);
    }

    private BigDecimal fee(TransactionEntity transaction) {
        return transaction.getFee() == null ? BigDecimal.ZERO : transaction.getFee();
    }
}
