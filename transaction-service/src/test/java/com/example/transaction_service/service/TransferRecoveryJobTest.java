package com.example.transaction_service.service;

import com.example.transaction_service.config.TransactionMetrics;
import com.example.transaction_service.domain.PaymentType;
import com.example.transaction_service.domain.TransactionStatus;
import com.example.transaction_service.entity.TransactionEntity;
import com.example.transaction_service.entity.WalletEntity;
import com.example.transaction_service.repository.TransactionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("TransferRecoveryJob: временный сбой не возвращает деньги")
class TransferRecoveryJobTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2025-01-01T00:00:00Z"), ZoneOffset.UTC);

    @Mock
    private TransactionRepository transactions;

    @Mock
    private WalletService walletService;

    @Mock
    private TransactionMetrics metrics;

    @Mock
    private TransactionTemplate transactionTemplate;

    private TransferRecoveryJob job;

    @BeforeEach
    void setUp() {
        doAnswer(invocation -> {
            Consumer<org.springframework.transaction.TransactionStatus> action = invocation.getArgument(0);
            action.accept(mock(org.springframework.transaction.TransactionStatus.class));
            return null;
        }).when(transactionTemplate).executeWithoutResult(any());
        job = new TransferRecoveryJob(transactions, walletService, transactionTemplate, metrics, CLOCK);
    }

    @Test
    @DisplayName("DataAccessException при зачислении: возврата нет, нога остаётся PENDING, повтор доводит перевод")
    void transientFailureDoesNotRefundAndNextRunCompletes() {
        UUID sourceWallet = UUID.randomUUID();
        UUID targetWallet = UUID.randomUUID();
        UUID targetUser = UUID.randomUUID();
        UUID group = UUID.randomUUID();

        TransactionEntity out = new TransactionEntity();
        out.setUid(UUID.randomUUID());
        out.setGroupUid(group);
        out.setUserUid(UUID.randomUUID());
        out.setWalletUid(sourceWallet);
        out.setTargetWalletUid(targetWallet);
        out.setAmount(new BigDecimal("100"));
        out.setFee(new BigDecimal("1"));
        out.setType(PaymentType.TRANSFER_OUT);
        out.setStatus(TransactionStatus.PENDING);

        WalletEntity target = new WalletEntity();
        target.setUid(targetWallet);
        target.setUserUid(targetUser);
        target.setStatus("ACTIVE");

        when(transactions.findByTypeAndStatus(PaymentType.TRANSFER_OUT, TransactionStatus.PENDING))
                .thenReturn(List.of(out));
        when(transactions.findByTypeAndStatus(PaymentType.TRANSFER_IN, TransactionStatus.PENDING))
                .thenReturn(List.of());
        when(transactions.findForUpdate(out.getUid())).thenReturn(Optional.of(out));
        when(transactions.findByGroupUidAndType(group, PaymentType.TRANSFER_IN)).thenReturn(Optional.empty());
        when(walletService.require(targetWallet)).thenReturn(target);

        // Временный сбой БД при зачислении.
        doThrow(new DataAccessResourceFailureException("temporary db outage"))
                .when(walletService).credit(targetWallet, targetUser, new BigDecimal("100"));

        job.recover();

        assertThat(out.getStatus()).isEqualTo(TransactionStatus.PENDING);
        verify(walletService, never()).credit(eq(sourceWallet), any(), any());
        verify(transactions, never()).save(out);

        // Следующий запуск: зачисление прошло один раз, обе ноги завершены без возврата.
        doAnswer(invocation -> null).when(walletService).credit(targetWallet, targetUser, new BigDecimal("100"));
        job.recover();

        assertThat(out.getStatus()).isEqualTo(TransactionStatus.COMPLETED);
        verify(walletService, times(2)).credit(targetWallet, targetUser, new BigDecimal("100"));
        verify(walletService, never()).credit(eq(sourceWallet), any(), any());
        verify(transactions).saveAndFlush(any(TransactionEntity.class));

        // Повторный запуск после успеха больше не трогает ни баланс, ни транзакции.
        job.recover();
        verify(walletService, times(2)).credit(targetWallet, targetUser, new BigDecimal("100"));
    }
}
