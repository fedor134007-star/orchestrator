package com.example.transaction_service.service;

import com.example.transaction_service.config.TransactionMetrics;
import com.example.transaction_service.domain.PaymentType;
import com.example.transaction_service.domain.TransactionStatus;
import com.example.transaction_service.entity.TransactionEntity;
import com.example.transaction_service.repository.TransactionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Восстановление переводов: перевод фиксируется двумя ногами (TRANSFER_OUT +
 * TRANSFER_IN), создаваемыми PENDING и завершаемыми в конце успешной операции.
 * Джоб находит только незавершённые (PENDING) сиротские ноги и компенсирует их:
 * OUT без IN — возврат списанного на кошелёк-источник; IN без OUT — снятие зачисленного.
 *
 * <p>Каждая нога обрабатывается в отдельной транзакции под блокировкой строки
 * (FOR UPDATE) с повторной проверкой статуса — повторный и параллельный запуск
 * не меняют баланс дважды. Завершённые/проваленные операции не выбираются.</p>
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
        recoverOutLegs();
        recoverInLegs();
    }

    private void recoverOutLegs() {
        for (TransactionEntity candidate :
                transactions.findByTypeAndStatus(PaymentType.TRANSFER_OUT, TransactionStatus.PENDING)) {
            try {
                transactionTemplate.executeWithoutResult(status -> recoverOutLeg(candidate.getUid()));
            } catch (Exception ex) {
                log.warn("TRANSFER_RECOVERY: не удалось обработать TRANSFER_OUT {}: {}",
                        candidate.getUid(), ex.getMessage());
            }
        }
    }

    private void recoverInLegs() {
        for (TransactionEntity candidate :
                transactions.findByTypeAndStatus(PaymentType.TRANSFER_IN, TransactionStatus.PENDING)) {
            try {
                transactionTemplate.executeWithoutResult(status -> recoverInLeg(candidate.getUid()));
            } catch (Exception ex) {
                log.warn("TRANSFER_RECOVERY: не удалось обработать TRANSFER_IN {}: {}",
                        candidate.getUid(), ex.getMessage());
            }
        }
    }

    private void recoverOutLeg(UUID uid) {
        TransactionEntity outLeg = transactions.findForUpdate(uid).orElse(null);
        if (!isStillOrphan(outLeg)) {
            return;
        }
        boolean hasPair = transactions
                .findByGroupUidAndType(outLeg.getGroupUid(), PaymentType.TRANSFER_IN)
                .isPresent();
        if (hasPair) {
            // Пара существует — перевод фактически прошёл, баланс не трогаем.
            return;
        }
        log.error("TRANSFER_RECOVERY: нога TRANSFER_OUT {} без парной TRANSFER_IN — компенсация",
                outLeg.getUid());
        walletService.credit(outLeg.getWalletUid(), outLeg.getAmount().add(fee(outLeg)));
        outLeg.setStatus(TransactionStatus.FAILED);
        outLeg.setFailureReason("TRANSFER_RECOVERY: нет парной TRANSFER_IN");
        outLeg.setModifiedAt(OffsetDateTime.now(clock));
        transactions.save(outLeg);
        metrics.transferRecovered(PaymentType.TRANSFER_OUT);
    }

    private void recoverInLeg(UUID uid) {
        TransactionEntity inLeg = transactions.findForUpdate(uid).orElse(null);
        if (!isStillOrphan(inLeg)) {
            return;
        }
        boolean hasPair = transactions
                .findByGroupUidAndType(inLeg.getGroupUid(), PaymentType.TRANSFER_OUT)
                .isPresent();
        if (hasPair) {
            return;
        }
        log.error("TRANSFER_RECOVERY: нога TRANSFER_IN {} без парной TRANSFER_OUT — откат зачисления",
                inLeg.getUid());
        walletService.debit(inLeg.getWalletUid(), inLeg.getAmount());
        inLeg.setStatus(TransactionStatus.FAILED);
        inLeg.setFailureReason("TRANSFER_RECOVERY: нет парной TRANSFER_OUT");
        inLeg.setModifiedAt(OffsetDateTime.now(clock));
        transactions.save(inLeg);
        metrics.transferRecovered(PaymentType.TRANSFER_IN);
    }

    /** Повторная проверка под блокировкой: только PENDING-нога с группой. */
    private boolean isStillOrphan(TransactionEntity leg) {
        return leg != null
                && TransactionStatus.PENDING.equals(leg.getStatus())
                && leg.getGroupUid() != null;
    }

    private BigDecimal fee(TransactionEntity transaction) {
        return transaction.getFee() == null ? BigDecimal.ZERO : transaction.getFee();
    }
}
