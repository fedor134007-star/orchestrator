package com.example.transaction_service.service;

import java.math.BigDecimal;

/** Контракт расчёта условий операции. */
public interface ConditionCalculator {

    BigDecimal fee(BigDecimal amount);

    BigDecimal total(BigDecimal amount);
}
