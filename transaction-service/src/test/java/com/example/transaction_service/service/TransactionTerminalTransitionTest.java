package com.example.transaction_service.service;

import com.example.transaction_service.config.TransactionMetrics;
import com.example.transaction_service.domain.PaymentType;
import com.example.transaction_service.domain.TransactionStatus;
import com.example.transaction_service.entity.TransactionEntity;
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
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("TransactionTerminalTransition: общий переход и события")
class TransactionTerminalTransitionTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2025-01-01T00:00:00Z"), ZoneOffset.UTC);

    @Mock
    private TransactionRepository transactions;

    @Mock
    private WalletService walletService;

    @Mock
    private OutboxService outbox;

    @Mock
    private KafkaTopics topics;

    @Mock
    private TransactionMetrics metrics;

    private TransactionTerminalTransition transition;

    @BeforeEach
    void setUp() {
        transition = new TransactionTerminalTransition(transactions, walletService, outbox, topics, CLOCK, metrics);
    }

    @Test
    @DisplayName("депозит SUCCESS зачисляет сумму минус сохранённую комиссию")
    void depositSuccessCreditsNetAmount() {
        TransactionEntity tx = transaction(PaymentType.DEPOSIT, "100", "1.00");

        transition.finalizeSuccess(tx);

        verify(walletService).credit(tx.getWalletUid(), tx.getUserUid(), new BigDecimal("99.00"));
        assertThat(tx.getStatus()).isEqualTo(TransactionStatus.COMPLETED);
        verifySingleStatusEvent(tx);
    }

    @Test
    @DisplayName("депозит SUCCESS без комиссии зачисляет полную сумму")
    void depositSuccessWithoutFeeCreditsAmount() {
        TransactionEntity tx = transaction(PaymentType.DEPOSIT, "100", null);

        transition.finalizeSuccess(tx);

        verify(walletService).credit(tx.getWalletUid(), tx.getUserUid(), new BigDecimal("100"));
        assertThat(tx.getStatus()).isEqualTo(TransactionStatus.COMPLETED);
    }

    @Test
    @DisplayName("вывод FAILED возвращает сумму вместе с комиссией")
    void withdrawalFailedRefundsWithFee() {
        TransactionEntity tx = transaction(PaymentType.WITHDRAWAL, "50", "0.50");

        transition.finalizeFailed(tx, "INSUFFICIENT_FUNDS_EXTERNAL");

        verify(walletService).credit(tx.getWalletUid(), tx.getUserUid(), new BigDecimal("50.50"));
        assertThat(tx.getStatus()).isEqualTo(TransactionStatus.FAILED);
        assertThat(tx.getFailureReason()).isEqualTo("INSUFFICIENT_FUNDS_EXTERNAL");
        verifySingleStatusEvent(tx);
    }

    @Test
    @DisplayName("вывод SUCCESS не меняет баланс")
    void withdrawalSuccessDoesNotCredit() {
        TransactionEntity tx = transaction(PaymentType.WITHDRAWAL, "50", "0.50");

        transition.finalizeSuccess(tx);

        verifyNoInteractions(walletService);
        assertThat(tx.getStatus()).isEqualTo(TransactionStatus.COMPLETED);
    }

    @Test
    @DisplayName("отмена вывода: FAILED с причиной CANCELLED и возврат суммы с комиссией")
    void cancelWithdrawalRefundsAndMarksCancelled() {
        TransactionEntity tx = transaction(PaymentType.WITHDRAWAL, "50", "0.50");

        transition.cancel(tx);

        verify(walletService).credit(tx.getWalletUid(), tx.getUserUid(), new BigDecimal("50.50"));
        assertThat(tx.getStatus()).isEqualTo(TransactionStatus.FAILED);
        assertThat(tx.getFailureReason()).isEqualTo("CANCELLED");
        verifySingleStatusEvent(tx);
    }

    @Test
    @DisplayName("отмена депозита не двигает баланс")
    void cancelDepositDoesNotCredit() {
        TransactionEntity tx = transaction(PaymentType.DEPOSIT, "100", "1.00");

        transition.cancel(tx);

        verifyNoInteractions(walletService);
        assertThat(tx.getStatus()).isEqualTo(TransactionStatus.FAILED);
        assertThat(tx.getFailureReason()).isEqualTo("CANCELLED");
    }

    @Test
    @DisplayName("переход для не-PENDING операции запрещён")
    void transitionRequiresPending() {
        TransactionEntity tx = transaction(PaymentType.DEPOSIT, "100", null);
        tx.setStatus(TransactionStatus.COMPLETED);

        assertThatThrownBy(() -> transition.cancel(tx)).isInstanceOf(IllegalStateException.class);
    }

    private void verifySingleStatusEvent(TransactionEntity tx) {
        String topic = topics.transactionStatusChanged();
        verify(outbox).enqueue(eq(tx.getUid()), eq(tx.getUserUid()), eq(topic), any());
    }

    private TransactionEntity transaction(PaymentType type, String amount, String fee) {
        TransactionEntity tx = new TransactionEntity();
        tx.setUid(UUID.randomUUID());
        tx.setUserUid(UUID.randomUUID());
        tx.setWalletUid(UUID.randomUUID());
        tx.setType(type);
        tx.setStatus(TransactionStatus.PENDING);
        tx.setAmount(new BigDecimal(amount));
        tx.setFee(fee == null ? null : new BigDecimal(fee));
        return tx;
    }
}
