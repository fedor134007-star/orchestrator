package com.example.transaction_service.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("ConditionCalculator: комиссия и итоговая сумма")
class ConditionCalculatorTest {

    private final ConditionCalculator calculator = new FeeConditionCalculator(new BigDecimal("0.01"));

    @Test
    @DisplayName("комиссия — 1% от суммы")
    void feeIsOnePercent() {
        assertThat(calculator.fee(new BigDecimal("100")))
                .isEqualByComparingTo("1.00");
    }

    @Test
    @DisplayName("итоговая сумма = сумма + комиссия")
    void totalIncludesFee() {
        assertThat(calculator.total(new BigDecimal("100")))
                .isEqualByComparingTo("101.00");
    }

    @Test
    @DisplayName("комиссия округляется до копеек")
    void feeIsRoundedToCents() {
        assertThat(calculator.fee(new BigDecimal("33.33")))
                .isEqualByComparingTo("0.33");
    }
}
