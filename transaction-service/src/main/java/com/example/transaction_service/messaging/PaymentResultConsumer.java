package com.example.transaction_service.messaging;

import com.example.transaction_service.service.PaymentFinalizationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Обработка результата платежа: финализация идёт в одной транзакции БД,
 * подтверждение сообщения — после успешного commit (транзакция вокруг слушателя).
 */
@Component
public class PaymentResultConsumer {

    private static final Logger log = LoggerFactory.getLogger(PaymentResultConsumer.class);

    private final PaymentFinalizationService finalization;
    private final ObjectMapper json;

    public PaymentResultConsumer(PaymentFinalizationService finalization, ObjectMapper json) {
        this.finalization = finalization;
        this.json = json;
    }

    @KafkaListener(topics = {
            "${app.kafka.deposit-completed:deposit.completed}",
            "${app.kafka.withdrawal-completed:withdrawal.completed}",
            "${app.kafka.withdrawal-failed:withdrawal.failed}"
    })
    public void onMessage(String payload) {
        PaymentResult result = json.readValue(payload, PaymentResult.class);
        log.info("Получен результат платежа {}: {}", result.transactionId(), result.status());
        finalization.finalize(result);
    }
}
