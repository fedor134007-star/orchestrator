package com.example.transaction_service.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** Расчёт условий операции: комиссия и итоговая сумма. */
@Component
public class FeeConditionCalculator implements ConditionCalculator {

    private final BigDecimal feeRate;

    public FeeConditionCalculator(@Value("${app.fee-rate:0.01}") BigDecimal feeRate) {
        this.feeRate = feeRate;
    }

    public BigDecimal fee(BigDecimal amount) {
        return amount.multiply(feeRate).setScale(2, RoundingMode.HALF_UP);
    }

    public BigDecimal total(BigDecimal amount) {
        return amount.add(fee(amount)).setScale(2, RoundingMode.HALF_UP);
    }
}
