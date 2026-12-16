package com.example.transaction_service.messaging;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Имена Kafka-топиков (вынесены из кода в конфигурацию). */
@Component
public class KafkaTopics {

    private final String depositRequested;
    private final String depositCompleted;
    private final String withdrawalRequested;
    private final String withdrawalCompleted;
    private final String withdrawalFailed;
    private final String paymentStatusUpdated;
    private final String paymentStatusUpdatedDlt;
    private final String transactionStatusChanged;

    public KafkaTopics(
            @Value("${app.kafka.deposit-requested:deposit.requested}") String depositRequested,
            @Value("${app.kafka.deposit-completed:deposit.completed}") String depositCompleted,
            @Value("${app.kafka.withdrawal-requested:withdrawal.requested}") String withdrawalRequested,
            @Value("${app.kafka.withdrawal-completed:withdrawal.completed}") String withdrawalCompleted,
            @Value("${app.kafka.withdrawal-failed:withdrawal.failed}") String withdrawalFailed,
            @Value("${app.kafka.payment-status-updated:payment.status.updated}") String paymentStatusUpdated,
            @Value("${app.kafka.payment-status-updated-dlt:payment.status.updated.dlt}") String paymentStatusUpdatedDlt,
            @Value("${app.kafka.transaction-status-changed:transaction.status.changed}") String transactionStatusChanged) {
        this.depositRequested = depositRequested;
        this.depositCompleted = depositCompleted;
        this.withdrawalRequested = withdrawalRequested;
        this.withdrawalCompleted = withdrawalCompleted;
        this.withdrawalFailed = withdrawalFailed;
        this.paymentStatusUpdated = paymentStatusUpdated;
        this.paymentStatusUpdatedDlt = paymentStatusUpdatedDlt;
        this.transactionStatusChanged = transactionStatusChanged;
    }

    public String depositRequested() {
        return depositRequested;
    }

    public String depositCompleted() {
        return depositCompleted;
    }

    public String withdrawalRequested() {
        return withdrawalRequested;
    }

    public String withdrawalCompleted() {
        return withdrawalCompleted;
    }

    public String withdrawalFailed() {
        return withdrawalFailed;
    }

    public String paymentStatusUpdated() {
        return paymentStatusUpdated;
    }

    public String paymentStatusUpdatedDlt() {
        return paymentStatusUpdatedDlt;
    }

    public String transactionStatusChanged() {
        return transactionStatusChanged;
    }
}
