package com.example.transaction_service.messaging;

import com.example.transaction_service.messaging.avro.PaymentStatusUpdated;
import com.example.transaction_service.service.PaymentFinalizationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Приём итогов платежа из общей темы payment.status.updated (Avro,
 * Schema Registry — Apicurio). Финализация идёт в одной транзакции БД;
 * невалидные события уходят в DLT через DefaultErrorHandler.
 */
@Component
public class PaymentResultConsumer {

    private static final Logger log = LoggerFactory.getLogger(PaymentResultConsumer.class);

    private final PaymentFinalizationService finalization;

    public PaymentResultConsumer(PaymentFinalizationService finalization) {
        this.finalization = finalization;
    }

    @KafkaListener(topics = "${app.kafka.payment-status-updated:payment.status.updated}",
            autoStartup = "${app.kafka.listener.auto-startup:true}")
    public void onMessage(PaymentStatusUpdated event) {
        log.info("Получен результат платежа {}: {}", event.getTransactionId(), event.getStatus());
        finalization.finalize(new PaymentResult(
                UUID.fromString(event.getTransactionId().toString()),
                event.getStatus() == null ? null : event.getStatus().name(),
                event.getAmount() == null ? null : new BigDecimal(event.getAmount().toString()),
                event.getFailureReason() == null ? null : event.getFailureReason().toString()));
    }
}
