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

    public KafkaTopics(
            @Value("${app.kafka.deposit-requested:deposit.requested}") String depositRequested,
            @Value("${app.kafka.deposit-completed:deposit.completed}") String depositCompleted,
            @Value("${app.kafka.withdrawal-requested:withdrawal.requested}") String withdrawalRequested,
            @Value("${app.kafka.withdrawal-completed:withdrawal.completed}") String withdrawalCompleted,
            @Value("${app.kafka.withdrawal-failed:withdrawal.failed}") String withdrawalFailed) {
        this.depositRequested = depositRequested;
        this.depositCompleted = depositCompleted;
        this.withdrawalRequested = withdrawalRequested;
        this.withdrawalCompleted = withdrawalCompleted;
        this.withdrawalFailed = withdrawalFailed;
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
}
