package com.example.transaction_service.service;

import com.example.transaction_service.entity.OutboxEventEntity;
import com.example.transaction_service.repository.OutboxEventRepository;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Transactional outbox: событие пишется в БД в одной транзакции с доменными изменениями,
 * а не отправляется в Kafka напрямую.
 */
@Service
public class OutboxServiceImpl implements OutboxService {

    private final OutboxEventRepository outbox;
    private final ObjectMapper json;
    private final Clock clock;

    public OutboxServiceImpl(OutboxEventRepository outbox, ObjectMapper json, Clock clock) {
        this.outbox = outbox;
        this.json = json;
        this.clock = clock;
    }

    public void enqueue(UUID aggregateId, UUID userUid, String topic, Object payload) {
        OutboxEventEntity event = new OutboxEventEntity();
        event.setId(UUID.randomUUID());
        event.setAggregateId(aggregateId);
        event.setUserUid(userUid);
        event.setTopic(topic);
        event.setPayload(json.writeValueAsString(payload));
        event.setTraceContext(MDC.get("traceId"));
        event.setCreatedAt(OffsetDateTime.now(clock));
        event.setAttempts(0);
        outbox.save(event);
    }
}
