package com.example.transaction_service.config;

import com.example.transaction_service.exception.InvalidPaymentEventException;
import com.example.transaction_service.messaging.KafkaTopics;
import io.apicurio.registry.serde.avro.AvroKafkaSerializer;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;

import java.util.HashMap;
import java.util.Map;

@Configuration
public class KafkaConfig {

    @Bean
    NewTopic depositRequestedTopic(KafkaTopics topics) {
        return TopicBuilder.name(topics.depositRequested()).partitions(1).replicas(1).build();
    }

    @Bean
    NewTopic withdrawalRequestedTopic(KafkaTopics topics) {
        return TopicBuilder.name(topics.withdrawalRequested()).partitions(1).replicas(1).build();
    }

    @Bean
    NewTopic paymentStatusUpdatedTopic(KafkaTopics topics) {
        return TopicBuilder.name(topics.paymentStatusUpdated()).partitions(1).replicas(1).build();
    }

    @Bean
    NewTopic paymentStatusUpdatedDltTopic(KafkaTopics topics) {
        return TopicBuilder.name(topics.paymentStatusUpdatedDlt()).partitions(1).replicas(1).build();
    }

    @Bean
    NewTopic transactionStatusChangedTopic(KafkaTopics topics) {
        return TopicBuilder.name(topics.transactionStatusChanged()).partitions(1).replicas(1).build();
    }

    /** JSON-продюсер для outbox (deposit.requested / withdrawal.requested / status.changed). */
    @Bean
    ProducerFactory<Object, Object> jsonProducerFactory(
            @Value("${spring.kafka.bootstrap-servers:localhost:9092}") String bootstrapServers) {
        Map<String, Object> props = new HashMap<>();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        return new DefaultKafkaProducerFactory<>(props);
    }

    @Bean
    KafkaTemplate<?, ?> kafkaTemplate(ProducerFactory<Object, Object> jsonProducerFactory) {
        return new KafkaTemplate<>(jsonProducerFactory);
    }

    /** Продюсер для DLT: Avro-сериализация с тем же Schema Registry. */
    @Bean
    ProducerFactory<Object, Object> dltProducerFactory(
            @Value("${spring.kafka.bootstrap-servers:localhost:9092}") String bootstrapServers,
            @Value("${app.schema-registry.url:http://schema-registry:8080/apis/registry/v2}") String registryUrl) {
        Map<String, Object> props = new HashMap<>();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, AvroKafkaSerializer.class);
        props.put("apicurio.registry.url", registryUrl);
        props.put("apicurio.registry.artifact-resolver-strategy",
                "io.apicurio.registry.serde.strategy.TopicIdStrategy");
        props.put("apicurio.registry.auto-register", "true");
        props.put("apicurio.registry.auto-register.if-exists", "RETURN_OR_UPDATE");
        return new DefaultKafkaProducerFactory<>(props);
    }

    @Bean
    KafkaTemplate<?, ?> dltKafkaTemplate(ProducerFactory<Object, Object> dltProducerFactory) {
        return new KafkaTemplate<>(dltProducerFactory);
    }

    /**
     * Три попытки с растущей задержкой (2с, затем 4с); после — в DLT.
     * Невалидные события (неверный итог, неизвестная транзакция, TRANSFER)
     * не ретраятся и уходят в DLT сразу.
     */
    @Bean
    DefaultErrorHandler paymentErrorHandler(KafkaTemplate<?, ?> dltKafkaTemplate,
                                            TransactionMetrics metrics) {
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(
                (KafkaOperations<Object, Object>) dltKafkaTemplate,
                (record, ex) -> new TopicPartition(record.topic() + ".dlt", record.partition()));
        DefaultErrorHandler handler = new DefaultErrorHandler((record, ex) -> {
            // Счётчик — только после подтверждённой отправки в DLT: если публикация упадёт,
            // recoverer.accept бросит исключение и метрика не увеличится.
            recoverer.accept(record, ex);
            metrics.dltPublished(isInvalidEvent(ex) ? "invalid_event" : "retries_exhausted");
        }, new GrowingBackOff(2000L, 4000L));
        handler.addNotRetryableExceptions(InvalidPaymentEventException.class);
        return handler;
    }

    private static boolean isInvalidEvent(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof InvalidPaymentEventException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }
}
