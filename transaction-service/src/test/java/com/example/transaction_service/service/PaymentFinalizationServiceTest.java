package com.example.transaction_service.service;

import com.example.transaction_service.domain.PaymentType;
import com.example.transaction_service.domain.TransactionStatus;
import com.example.transaction_service.entity.TransactionEntity;
import com.example.transaction_service.messaging.PaymentResult;
import com.example.transaction_service.config.TransactionMetrics;
import com.example.transaction_service.messaging.KafkaTopics;
import com.example.transaction_service.repository.TransactionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("PaymentFinalizationService: идемпотентная финализация")
class PaymentFinalizationServiceTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2025-01-01T00:00:00Z"), ZoneOffset.UTC);

    @Mock
    private TransactionRepository transactions;

    @Mock
    private WalletService walletService;

    @Mock
    private TransactionMetrics metrics;

    @Mock
    private OutboxService outbox;

    @Mock
    private KafkaTopics topics;

    private PaymentFinalizationService service;

    @BeforeEach
    void setUp() {
        service = new PaymentFinalizationServiceImpl(transactions, walletService, outbox, topics, CLOCK, metrics);
    }

    @Test
    @DisplayName("DepositCompleted зачисляет сумму и переводит операцию в COMPLETED")
    void depositCompletedCreditsWallet() {
        TransactionEntity transaction = transaction(PaymentType.DEPOSIT, TransactionStatus.PENDING, "100");
        when(transactions.findForUpdate(transaction.getUid())).thenReturn(Optional.of(transaction));

        service.finalize(new PaymentResult(transaction.getUid(), "SUCCESS", new BigDecimal("100"), null));

        verify(walletService).credit(transaction.getWalletUid(), new BigDecimal("100"));
        assertThat(transaction.getStatus()).isEqualTo(TransactionStatus.COMPLETED);
        String statusTopic = topics.transactionStatusChanged();
        verify(outbox).enqueue(org.mockito.ArgumentMatchers.eq(transaction.getUid()),
                org.mockito.ArgumentMatchers.eq(transaction.getUserUid()),
                org.mockito.ArgumentMatchers.eq(statusTopic),
                org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("повторное сообщение для завершённой операции ничего не меняет")
    void repeatedMessageIsNoOp() {
        TransactionEntity transaction = transaction(PaymentType.DEPOSIT, TransactionStatus.COMPLETED, "100");
        when(transactions.findForUpdate(transaction.getUid())).thenReturn(Optional.of(transaction));

        service.finalize(new PaymentResult(transaction.getUid(), "SUCCESS", new BigDecimal("100"), null));

        verifyNoInteractions(walletService);
        verify(transactions, never()).save(any());
    }

    @Test
    @DisplayName("WithdrawalFailed возвращает сумму вместе с комиссией и ставит FAILED")
    void withdrawalFailedRefunds() {
        TransactionEntity transaction = transaction(PaymentType.WITHDRAWAL, TransactionStatus.PENDING, "50");
        transaction.setFee(new BigDecimal("0.50"));
        when(transactions.findForUpdate(transaction.getUid())).thenReturn(Optional.of(transaction));

        service.finalize(new PaymentResult(transaction.getUid(), "FAILED", new BigDecimal("50"),
                "INSUFFICIENT_FUNDS_EXTERNAL"));

        verify(walletService).credit(transaction.getWalletUid(), new BigDecimal("50.50"));
        String statusTopic = topics.transactionStatusChanged();
        verify(outbox).enqueue(org.mockito.ArgumentMatchers.eq(transaction.getUid()),
                org.mockito.ArgumentMatchers.eq(transaction.getUserUid()),
                org.mockito.ArgumentMatchers.eq(statusTopic),
                org.mockito.ArgumentMatchers.any());
        assertThat(transaction.getStatus()).isEqualTo(TransactionStatus.FAILED);
        assertThat(transaction.getFailureReason()).isEqualTo("INSUFFICIENT_FUNDS_EXTERNAL");
    }

    private TransactionEntity transaction(PaymentType type, String status, String amount) {
        TransactionEntity transaction = new TransactionEntity();
        transaction.setUid(UUID.randomUUID());
        transaction.setType(type);
        transaction.setStatus(status);
        transaction.setWalletUid(UUID.randomUUID());
        transaction.setAmount(new BigDecimal(amount));
        return transaction;
    }
}
