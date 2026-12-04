package com.example.transaction_service.config;

import com.example.transaction_service.domain.PaymentType;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/** Счётчики по типам и статусам транзакций для Prometheus/Grafana. */
@Component
public class TransactionMetrics {

    private final MeterRegistry registry;

    public TransactionMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    public void created(PaymentType type, String status) {
        counter("transactions_created", type, status);
    }

    public void finalized(PaymentType type, String status) {
        counter("transactions_finalized", type, status);
    }

    private void counter(String name, PaymentType type, String status) {
        Counter.builder(name)
                .tag("type", type.name())
                .tag("status", status)
                .register(registry)
                .increment();
    }
}
