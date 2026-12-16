package com.example.transaction_service.service;

import java.util.UUID;

/** Контракт transactional outbox. */
public interface OutboxService {

    /**
     * Пишет исходящее событие в той же транзакции, что и доменные изменения.
     * {@code userUid} — шардирующий ключ (данные владельца живут на одном шарде).
     */
    void enqueue(UUID aggregateId, UUID userUid, String topic, Object payload);
}
