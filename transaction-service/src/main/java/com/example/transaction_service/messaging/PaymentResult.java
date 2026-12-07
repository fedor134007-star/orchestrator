package com.example.transaction_service.messaging;

import java.math.BigDecimal;
import java.util.UUID;

/** Результат обработки платежа внешним провайдером. */
public record PaymentResult(UUID transactionId, String status, BigDecimal amount, String failureReason) {
}
