package com.example.transaction_service.config;

import com.example.transaction_service.messaging.KafkaTopics;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

@Configuration
public class KafkaConfig {

    @Bean
    NewTopic depositRequestedTopic(KafkaTopics topics) {
        return TopicBuilder.name(topics.depositRequested()).partitions(1).replicas(1).build();
    }

    @Bean
    NewTopic depositCompletedTopic(KafkaTopics topics) {
        return TopicBuilder.name(topics.depositCompleted()).partitions(1).replicas(1).build();
    }

    @Bean
    NewTopic withdrawalRequestedTopic(KafkaTopics topics) {
        return TopicBuilder.name(topics.withdrawalRequested()).partitions(1).replicas(1).build();
    }

    @Bean
    NewTopic withdrawalCompletedTopic(KafkaTopics topics) {
        return TopicBuilder.name(topics.withdrawalCompleted()).partitions(1).replicas(1).build();
    }

    @Bean
    NewTopic withdrawalFailedTopic(KafkaTopics topics) {
        return TopicBuilder.name(topics.withdrawalFailed()).partitions(1).replicas(1).build();
    }
}
