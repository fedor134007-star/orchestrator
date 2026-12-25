package com.example.transaction_service.service;

import com.example.transaction_service.config.TransactionMetrics;
import com.example.transaction_service.domain.PaymentType;
import com.example.transaction_service.domain.TransactionStatus;
import com.example.transaction_service.entity.TransactionEntity;
import com.example.transaction_service.exception.InvalidPaymentEventException;
import com.example.transaction_service.messaging.PaymentResult;
import com.example.transaction_service.repository.TransactionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("PaymentFinalizationService: идемпотентная финализация")
class PaymentFinalizationServiceTest {

    @Mock
    private TransactionRepository transactions;

    @Mock
    private TransactionTerminalTransition transition;

    @Mock
    private TransactionMetrics metrics;

    private PaymentFinalizationServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new PaymentFinalizationServiceImpl(transactions, transition, metrics);
    }

    @Test
    @DisplayName("SUCCESS для PENDING вызывает общий защищённый переход")
    void depositCompletedUsesTerminalTransition() {
        TransactionEntity transaction = transaction(PaymentType.DEPOSIT, TransactionStatus.PENDING);
        when(transactions.findForUpdate(transaction.getUid())).thenReturn(Optional.of(transaction));

        service.finalize(new PaymentResult(transaction.getUid(), "SUCCESS", new BigDecimal("100"), null));

        verify(transition).finalizeSuccess(transaction);
        verify(metrics, never()).eventSkipped(any());
    }

    @Test
    @DisplayName("FAILED для PENDING передаёт причину в общий переход")
    void withdrawalFailedUsesTerminalTransition() {
        TransactionEntity transaction = transaction(PaymentType.WITHDRAWAL, TransactionStatus.PENDING);
        when(transactions.findForUpdate(transaction.getUid())).thenReturn(Optional.of(transaction));

        service.finalize(new PaymentResult(transaction.getUid(), "FAILED", new BigDecimal("50"),
                "INSUFFICIENT_FUNDS_EXTERNAL"));

        verify(transition).finalizeFailed(transaction, "INSUFFICIENT_FUNDS_EXTERNAL");
        verify(metrics, never()).eventSkipped(any());
    }

    @Test
    @DisplayName("повторное сообщение с тем же итогом — duplicate, переход не вызывается")
    void repeatedMessageIsDuplicateSkip() {
        TransactionEntity transaction = transaction(PaymentType.DEPOSIT, TransactionStatus.COMPLETED);
        when(transactions.findForUpdate(transaction.getUid())).thenReturn(Optional.of(transaction));

        service.finalize(new PaymentResult(transaction.getUid(), "SUCCESS", new BigDecimal("100"), null));

        verifyNoInteractions(transition);
        verify(metrics).eventSkipped("duplicate");
    }

    @Test
    @DisplayName("противоположный итог для завершённой операции — conflict")
    void oppositeOutcomeIsConflictSkip() {
        TransactionEntity transaction = transaction(PaymentType.DEPOSIT, TransactionStatus.COMPLETED);
        when(transactions.findForUpdate(transaction.getUid())).thenReturn(Optional.of(transaction));

        service.finalize(new PaymentResult(transaction.getUid(), "FAILED", new BigDecimal("100"), "LATE"));

        verifyNoInteractions(transition);
        verify(metrics).eventSkipped("conflict");
    }

    @Test
    @DisplayName("неизвестная транзакция — фатальная ошибка (DLT)")
    void unknownTransactionIsFatal() {
        UUID id = UUID.randomUUID();
        when(transactions.findForUpdate(id)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.finalize(new PaymentResult(id, "SUCCESS", BigDecimal.TEN, null)))
                .isInstanceOf(InvalidPaymentEventException.class);
    }

    @Test
    @DisplayName("событие для TRANSFER — фатальная ошибка (DLT)")
    void transferEventIsFatal() {
        TransactionEntity transaction = transaction(PaymentType.TRANSFER, TransactionStatus.COMPLETED);
        when(transactions.findForUpdate(transaction.getUid())).thenReturn(Optional.of(transaction));

        assertThatThrownBy(() -> service.finalize(
                new PaymentResult(transaction.getUid(), "SUCCESS", BigDecimal.TEN, null)))
                .isInstanceOf(InvalidPaymentEventException.class);
    }

    private TransactionEntity transaction(PaymentType type, String status) {
        TransactionEntity transaction = new TransactionEntity();
        transaction.setUid(UUID.randomUUID());
        transaction.setType(type);
        transaction.setStatus(status);
        transaction.setUserUid(UUID.randomUUID());
        transaction.setWalletUid(UUID.randomUUID());
        transaction.setAmount(new BigDecimal("100"));
        return transaction;
    }
}
