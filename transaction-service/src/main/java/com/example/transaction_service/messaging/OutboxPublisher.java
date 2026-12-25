package com.example.transaction_service.messaging;

import com.example.transaction_service.entity.OutboxEventEntity;
import com.example.transaction_service.repository.OutboxEventRepository;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Публикация outbox-событий: ретраи при ошибке, отметка {@code sent_at} после ack Kafka.
 * Запускается по расписанию, не внутри бизнес-транзакции.
 */
@Component
public class OutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);
    /** Полный W3C traceparent: версия, trace-id, parent-id, flags. */
    private static final Pattern TRACEPARENT =
            Pattern.compile("^[0-9a-f]{2}-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}$");

    private final OutboxEventRepository outbox;
    private final KafkaTemplate<?, ?> kafkaTemplate;
    private final Clock clock;

    public OutboxPublisher(OutboxEventRepository outbox,
                           @org.springframework.beans.factory.annotation.Qualifier("kafkaTemplate")
                           KafkaTemplate<?, ?> kafkaTemplate,
                           Clock clock) {
        this.outbox = outbox;
        this.kafkaTemplate = kafkaTemplate;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${app.outbox.publish-delay-ms:1000}")
    @Transactional
    public void publish() {
        List<OutboxEventEntity> pending =
                outbox.findBySentAtIsNullOrderByCreatedAtAsc(PageRequest.of(0, 50));
        for (OutboxEventEntity event : pending) {
            try {
                ProducerRecord<Object, Object> record = new ProducerRecord<>(
                        event.getTopic(), event.getAggregateId().toString(), event.getPayload());
                if (event.getTraceContext() != null && TRACEPARENT.matcher(event.getTraceContext()).matches()) {
                    record.headers().add("traceparent",
                            event.getTraceContext().getBytes(StandardCharsets.UTF_8));
                } else if (event.getTraceContext() != null) {
                    log.warn("outbox-событие {}: некорректный traceparent, пропускаю заголовок: {}",
                            event.getId(), event.getTraceContext());
                }
                @SuppressWarnings("unchecked")
                var future = ((KafkaTemplate<Object, Object>) kafkaTemplate).send(record);
                future.get(5, TimeUnit.SECONDS);

                event.setSentAt(OffsetDateTime.now(clock));
                event.setAttempts(event.getAttempts() + 1);
                outbox.save(event);
            } catch (Exception ex) {
                event.setAttempts(event.getAttempts() + 1);
                outbox.save(event);
                log.warn("Не удалось отправить outbox-событие {} в топик {}: {}",
                        event.getId(), event.getTopic(), ex.getMessage());
            }
        }
    }
}
