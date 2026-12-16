package com.example.transaction_service.service;

import com.example.transaction_service.domain.PaymentType;
import com.example.transaction_service.domain.TransactionStatus;
import com.example.transaction_service.entity.TransactionEntity;
import com.example.transaction_service.repository.TransactionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.OffsetDateTime;

/**
 * Восстановление переводов: перевод фиксируется двумя ногами (TRANSFER_OUT +
 * TRANSFER_IN) в одной XA-транзакции, но при сбоях между шардами может остаться
 * сиротская нога. Джоб находит такие ноги и компенсирует их:
 * OUT без IN — возврат списанного на кошелёк-источник; IN без OUT — снятие зачисленного.
 */
@Component
public class TransferRecoveryJob {

    private static final Logger log = LoggerFactory.getLogger(TransferRecoveryJob.class);

    private final TransactionRepository transactions;
    private final WalletService walletService;
    private final Clock clock;

    public TransferRecoveryJob(TransactionRepository transactions, WalletService walletService, Clock clock) {
        this.transactions = transactions;
        this.walletService = walletService;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${app.transfer-recovery.delay-ms:30000}",
            initialDelayString = "${app.transfer-recovery.initial-delay-ms:60000}")
    @Transactional
    public void recover() {
        recoverOutLegs();
        recoverInLegs();
    }

    private void recoverOutLegs() {
        for (TransactionEntity outLeg : transactions.findByType(PaymentType.TRANSFER_OUT)) {
            if (outLeg.getGroupUid() == null) {
                continue;
            }
            boolean hasPair = transactions
                    .findByGroupUidAndType(outLeg.getGroupUid(), PaymentType.TRANSFER_IN)
                    .isPresent();
            if (hasPair) {
                continue;
            }
            log.error("TRANSFER_RECOVERY: нога TRANSFER_OUT {} без парной TRANSFER_IN — компенсация",
                    outLeg.getUid());
            // Возврат списанной суммы и комиссии владельцу-источнику.
            walletService.credit(outLeg.getWalletUid(), outLeg.getAmount().add(outLeg.getFee()));
            outLeg.setStatus(TransactionStatus.FAILED);
            outLeg.setFailureReason("TRANSFER_RECOVERY: нет парной TRANSFER_IN");
            outLeg.setModifiedAt(OffsetDateTime.now(clock));
            transactions.save(outLeg);
        }
    }

    private void recoverInLegs() {
        for (TransactionEntity inLeg : transactions.findByType(PaymentType.TRANSFER_IN)) {
            if (inLeg.getGroupUid() == null) {
                continue;
            }
            boolean hasPair = transactions
                    .findByGroupUidAndType(inLeg.getGroupUid(), PaymentType.TRANSFER_OUT)
                    .isPresent();
            if (hasPair) {
                continue;
            }
            log.error("TRANSFER_RECOVERY: нога TRANSFER_IN {} без парной TRANSFER_OUT — откат зачисления",
                    inLeg.getUid());
            walletService.debit(inLeg.getWalletUid(), inLeg.getAmount());
            inLeg.setStatus(TransactionStatus.FAILED);
            inLeg.setFailureReason("TRANSFER_RECOVERY: нет парной TRANSFER_OUT");
            inLeg.setModifiedAt(OffsetDateTime.now(clock));
            transactions.save(inLeg);
        }
    }
}
