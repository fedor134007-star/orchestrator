package com.example.transaction_service.service;

import com.example.transaction_service.domain.PaymentType;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** Расчёт условий операции: комиссия и итоговая сумма по типу операции. */
@Component
public class FeeConditionCalculator implements ConditionCalculator {

    private final BigDecimal depositRate;
    private final BigDecimal withdrawalRate;
    private final BigDecimal transferForeignRate;

    public FeeConditionCalculator(
            @Value("${app.fee.deposit-rate:0}") BigDecimal depositRate,
            @Value("${app.fee.withdrawal-rate:0.01}") BigDecimal withdrawalRate,
            @Value("${app.fee.transfer-foreign-rate:0.005}") BigDecimal transferForeignRate) {
        this.depositRate = depositRate;
        this.withdrawalRate = withdrawalRate;
        this.transferForeignRate = transferForeignRate;
    }

    @Override
    public BigDecimal fee(PaymentType type, BigDecimal amount, boolean ownTransfer) {
        BigDecimal rate = switch (type) {
            case DEPOSIT -> depositRate;
            case WITHDRAWAL -> withdrawalRate;
            case TRANSFER -> ownTransfer ? BigDecimal.ZERO : transferForeignRate;
            case TRANSFER_OUT, TRANSFER_IN -> throw new IllegalStateException(
                    "Ноги перевода не тарифицируются отдельно");
        };
        return amount.multiply(rate).setScale(2, RoundingMode.HALF_UP);
    }

    /**
     * Итоговая сумма операции: для депозита комиссия удерживается из суммы
     * (клиент получает amount - fee), для вывода/перевода — списывается сверху
     * (amount + fee).
     */
    @Override
    public BigDecimal total(PaymentType type, BigDecimal amount, boolean ownTransfer) {
        BigDecimal fee = fee(type, amount, ownTransfer);
        BigDecimal total = type == PaymentType.DEPOSIT ? amount.subtract(fee) : amount.add(fee);
        return total.setScale(2, RoundingMode.HALF_UP);
    }
}
