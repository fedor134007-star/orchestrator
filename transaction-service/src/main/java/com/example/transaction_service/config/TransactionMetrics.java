package com.example.transaction_service.config;

import com.example.transaction_service.domain.PaymentType;
import com.example.transaction_service.repository.OutboxEventRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/** Метрики транзакций: создание/финализация/пропуски событий/DLT/recovery/очередь outbox. */
@Component
public class TransactionMetrics {

    private final MeterRegistry registry;

    public TransactionMetrics(MeterRegistry registry, OutboxEventRepository outbox) {
        this.registry = registry;
        // Размер неотправленной очереди outbox — для алертов по отставанию публикации.
        Gauge.builder("transaction.outbox.unsent", outbox, OutboxEventRepository::countBySentAtIsNull)
                .description("Количество неотправленных outbox-событий")
                .register(registry);
    }

    public void created(PaymentType type, String status) {
        counter("transactions_created", type, status);
    }

    public void finalized(PaymentType type, String status) {
        counter("transactions_finalized", type, status);
    }

    /** Пропущенное событие платежа: reason = duplicate | conflict. */
    public void eventSkipped(String reason) {
        Counter.builder("transaction.event.skipped")
                .description("События платежа, пропущенные идемпотентным обработчиком")
                .tag("reason", reason)
                .register(registry)
                .increment();
    }

    /** Публикация в DLT: reason = invalid_event | retries_exhausted. */
    public void dltPublished(String reason) {
        Counter.builder("transaction.event.dlt")
                .description("События платежа, отправленные в DLT")
                .tag("reason", reason)
                .register(registry)
                .increment();
    }

    /** Восстановленный перевод: leg = TRANSFER_OUT | TRANSFER_IN. */
    public void transferRecovered(PaymentType leg) {
        Counter.builder("transaction.transfer.recovered")
                .description("Сиротские ноги перевода, компенсированные recovery-джобом")
                .tag("leg", leg.name())
                .register(registry)
                .increment();
    }

    private void counter(String name, PaymentType type, String status) {
        Counter.builder(name)
                .tag("type", type.name())
                .tag("status", status)
                .register(registry)
                .increment();
    }
}
