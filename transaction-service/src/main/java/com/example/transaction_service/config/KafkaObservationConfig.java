package com.example.transaction_service.config;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ContainerCustomizer;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;

/**
 * Включает наблюдения (Micrometer/OpenTelemetry) для Kafka-слушателей: обработчик
 * извлекает W3C traceparent из заголовка записи и продолжает исходную трассу.
 */
@Configuration
public class KafkaObservationConfig {

    @Bean
    ContainerCustomizer<Object, Object, ConcurrentMessageListenerContainer<Object, Object>> kafkaObservationCustomizer(
            ObservationRegistry observationRegistry) {
        return container -> {
            container.getContainerProperties().setObservationEnabled(true);
            container.getContainerProperties().setObservationRegistry(observationRegistry);
        };
    }
}
