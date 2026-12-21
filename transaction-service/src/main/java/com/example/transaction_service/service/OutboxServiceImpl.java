package com.example.transaction_service.service;

import com.example.transaction_service.entity.OutboxEventEntity;
import com.example.transaction_service.repository.OutboxEventRepository;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Transactional outbox: событие пишется в БД в одной транзакции с доменными изменениями,
 * а не отправляется в Kafka напрямую.
 *
 * <p>В {@code trace_context} сохраняется полный W3C {@code traceparent}
 * (версия + traceId + spanId родителя + flags), а не только traceId — публикатор
 * передаёт его в Kafka заголовком, и обработчик продолжает исходную трассу.</p>
 */
@Service
public class OutboxServiceImpl implements OutboxService {

    private final OutboxEventRepository outbox;
    private final ObjectMapper json;
    private final Clock clock;
    private final Tracer tracer;

    public OutboxServiceImpl(OutboxEventRepository outbox, ObjectMapper json, Clock clock, Tracer tracer) {
        this.outbox = outbox;
        this.json = json;
        this.clock = clock;
        this.tracer = tracer;
    }

    public void enqueue(UUID aggregateId, UUID userUid, String topic, Object payload) {
        OutboxEventEntity event = new OutboxEventEntity();
        event.setId(UUID.randomUUID());
        event.setAggregateId(aggregateId);
        event.setUserUid(userUid);
        event.setTopic(topic);
        event.setPayload(json.writeValueAsString(payload));
        event.setTraceContext(currentTraceparent());
        event.setCreatedAt(OffsetDateTime.now(clock));
        event.setAttempts(0);
        outbox.save(event);
    }

    /** W3C traceparent текущего span: 00-<traceId>-<parentSpanId>-<flags>. */
    private String currentTraceparent() {
        Span span = tracer.currentSpan();
        if (span == null || span.isNoop()) {
            return null;
        }
        TraceContext context = span.context();
        if (context == null || context.traceId() == null || context.spanId() == null) {
            return null;
        }
        String flags = Boolean.TRUE.equals(context.sampled()) ? "01" : "00";
        return "00-" + context.traceId() + "-" + context.spanId() + "-" + flags;
    }
}
