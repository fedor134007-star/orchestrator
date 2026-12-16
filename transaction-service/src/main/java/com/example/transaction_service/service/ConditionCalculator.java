package com.example.transaction_service.service;

import com.example.transaction_service.domain.PaymentType;

import java.math.BigDecimal;

/** Контракт расчёта условий операции: комиссия и итоговая сумма. */
public interface ConditionCalculator {

    /**
     * Комиссия по типу операции: депозит — 0%, вывод — 1%, перевод между своими
     * кошельками — 0%, перевод другому пользователю — 0.5%.
     */
    BigDecimal fee(PaymentType type, BigDecimal amount, boolean ownTransfer);

    BigDecimal total(PaymentType type, BigDecimal amount, boolean ownTransfer);
}
