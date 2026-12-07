package com.example.transaction_service.service;

import java.util.UUID;

/** Контракт transactional outbox. */
public interface OutboxService {

    /** Пишет исходящее событие в той же транзакции, что и доменные изменения. */
    void enqueue(UUID aggregateId, String topic, Object payload);
}
