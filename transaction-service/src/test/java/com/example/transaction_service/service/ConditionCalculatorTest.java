package com.example.transaction_service.service;

import com.example.transaction_service.domain.PaymentType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("ConditionCalculator: комиссия и итоговая сумма")
class ConditionCalculatorTest {

    private final ConditionCalculator calculator = new FeeConditionCalculator(
            BigDecimal.ZERO, new BigDecimal("0.01"), new BigDecimal("0.005"));

    @Test
    @DisplayName("депозит — без комиссии")
    void depositIsFree() {
        assertThat(calculator.fee(PaymentType.DEPOSIT, new BigDecimal("100"), false))
                .isEqualByComparingTo("0.00");
    }

    @Test
    @DisplayName("вывод — 1% и округление до копеек")
    void withdrawalIsOnePercent() {
        assertThat(calculator.fee(PaymentType.WITHDRAWAL, new BigDecimal("100"), false))
                .isEqualByComparingTo("1.00");
        assertThat(calculator.fee(PaymentType.WITHDRAWAL, new BigDecimal("33.33"), false))
                .isEqualByComparingTo("0.33");
    }

    @Test
    @DisplayName("свой перевод — без комиссии, чужой — 0.5%")
    void transferRates() {
        assertThat(calculator.fee(PaymentType.TRANSFER, new BigDecimal("100"), true))
                .isEqualByComparingTo("0.00");
        assertThat(calculator.fee(PaymentType.TRANSFER, new BigDecimal("100"), false))
                .isEqualByComparingTo("0.50");
    }

    @Test
    @DisplayName("итоговая сумма = сумма + комиссия")
    void totalIncludesFee() {
        assertThat(calculator.total(PaymentType.WITHDRAWAL, new BigDecimal("100"), false))
                .isEqualByComparingTo("101.00");
    }
}
