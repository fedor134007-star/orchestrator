package com.example.transaction_service;

import com.example.transaction_service.messaging.avro.PaymentStatus;
import com.example.transaction_service.messaging.avro.PaymentStatusUpdated;
import com.example.transaction_service.service.WalletService;
import io.apicurio.registry.serde.avro.AvroKafkaSerializer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.GenericContainer;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/** Ретраи финализации при временном отказе БД: 3 попытки с паузами 2с и 4с. */
@SpringBootTest
@EmbeddedKafka(partitions = 1, topics = {"payment.status.updated", "payment.status.updated.dlt"})
@TestPropertySource(properties = {
        "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
        "app.outbox.publish-delay-ms=3600000",
        "app.transfer-recovery.delay-ms=3600000",
        "app.transfer-recovery.initial-delay-ms=3600000",
        "app.sharding.enabled=false",
        "app.security.enabled=false",
        "spring.flyway.enabled=true",
        "logging.level.root=WARN"
})
@Import(OpenSecurityTestConfig.class)
@DisplayName("Kafka retry: растущая задержка 2с → 4с, затем успех")
class KafkaRetryIntegrationTest {

    static final org.testcontainers.postgresql.PostgreSQLContainer POSTGRES =
            new org.testcontainers.postgresql.PostgreSQLContainer("postgres:17");
    static final GenericContainer REGISTRY = new GenericContainer("apicurio/apicurio-registry-mem:2.6.9.Final")
            .withExposedPorts(8080);

    static {
        POSTGRES.start();
        REGISTRY.start();
    }

    private static String registryUrl() {
        return "http://localhost:" + REGISTRY.getMappedPort(8080) + "/apis/registry/v2";
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.kafka.properties.apicurio.registry.url", KafkaRetryIntegrationTest::registryUrl);
        registry.add("app.schema-registry.url", KafkaRetryIntegrationTest::registryUrl);
    }

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private EmbeddedKafkaBroker embeddedKafka;

    @Autowired
    private MeterRegistry meterRegistry;

    @MockitoBean
    private WalletService walletService;

    @Test
    @DisplayName("три попытки с интервалами ~2с и ~4с, затем финализация проходит")
    void transientDatabaseFailureIsRetriedWithGrowingBackoff() throws Exception {
        List<Long> attemptTimes = Collections.synchronizedList(new ArrayList<>());
        Answer<Void> answer = invocation -> {
            attemptTimes.add(System.currentTimeMillis());
            if (attemptTimes.size() <= 2) {
                throw new DataAccessResourceFailureException("transient DB outage");
            }
            return null;
        };
        doAnswer(answer).when(walletService).credit(any(), any(), any());

        UUID transactionId = UUID.randomUUID();
        jdbc.update("""
                insert into transactions (uid, created_at, modified_at, user_uid, wallet_uid,
                                          amount, type, status, fee)
                values (?, now(), now(), ?, ?, 100, 'DEPOSIT', 'PENDING', 0)
                """, transactionId, UUID.randomUUID(), UUID.randomUUID());

        sendStatus(transactionId, PaymentStatus.SUCCESS, 100, null);

        long deadline = System.currentTimeMillis() + 20_000;
        while (System.currentTimeMillis() < deadline
                && (attemptTimes.size() < 3 || !"COMPLETED".equals(status(transactionId)))) {
            Thread.sleep(100);
        }

        assertThat(attemptTimes).hasSize(3);
        long firstGap = attemptTimes.get(1) - attemptTimes.get(0);
        long secondGap = attemptTimes.get(2) - attemptTimes.get(1);
        assertThat(firstGap).isGreaterThanOrEqualTo(1900);
        assertThat(secondGap).isGreaterThanOrEqualTo(3800);
        assertThat(secondGap).isGreaterThan(firstGap + 1000);
        assertThat(status(transactionId)).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("select status from transactions where uid = ?",
                String.class, transactionId)).isEqualTo("COMPLETED");
    }

    @Test
    @DisplayName("постоянный отказ БД: 3 попытки, затем DLT и метрика retries_exhausted")
    void permanentDatabaseFailureGoesToDltAfterRetries() throws Exception {
        List<Long> attemptTimes = Collections.synchronizedList(new ArrayList<>());
        doAnswer(invocation -> {
            attemptTimes.add(System.currentTimeMillis());
            throw new DataAccessResourceFailureException("database is down");
        }).when(walletService).credit(any(), any(), any());

        var counter = meterRegistry.find("transaction.event.dlt").tag("reason", "retries_exhausted").counter();
        double dltBefore = counter == null ? 0 : counter.count();

        UUID transactionId = UUID.randomUUID();
        jdbc.update("""
                insert into transactions (uid, created_at, modified_at, user_uid, wallet_uid,
                                          amount, type, status, fee)
                values (?, now(), now(), ?, ?, 100, 'DEPOSIT', 'PENDING', 0)
                """, transactionId, UUID.randomUUID(), UUID.randomUUID());

        sendStatus(transactionId, PaymentStatus.SUCCESS, 100, null);

        long deadline = System.currentTimeMillis() + 20_000;
        while (System.currentTimeMillis() < deadline && attemptTimes.size() < 3) {
            Thread.sleep(100);
        }
        // Даём обработчику опубликовать событие в DLT и выставить метрику.
        Thread.sleep(1000);

        assertThat(attemptTimes).hasSize(3);
        assertThat(status(transactionId)).isEqualTo("PENDING");

        // Метрика — только после подтверждённой публикации; проверяем само сообщение в DLT
        // с исходным ключом (transactionId).
        assertThat(awaitDltRecord(transactionId.toString(), 10_000)).isTrue();
        var updated = meterRegistry.find("transaction.event.dlt").tag("reason", "retries_exhausted").counter();
        assertThat(updated == null ? 0 : updated.count()).isEqualTo(dltBefore + 1);
    }

    private boolean awaitDltRecord(String key, long timeoutMs) {
        Properties props = new Properties();
        props.put("bootstrap.servers", embeddedKafka.getBrokersAsString());
        props.put("group.id", "dlt-test-" + UUID.randomUUID());
        props.put("auto.offset.reset", "earliest");
        props.put("key.deserializer", StringDeserializer.class.getName());
        props.put("value.deserializer", ByteArrayDeserializer.class.getName());
        long deadline = System.currentTimeMillis() + timeoutMs;
        try (KafkaConsumer<String, byte[]> consumer = new KafkaConsumer<>(props)) {
            consumer.subscribe(List.of("payment.status.updated.dlt"));
            while (System.currentTimeMillis() < deadline) {
                ConsumerRecords<String, byte[]> records = consumer.poll(Duration.ofMillis(200));
                for (ConsumerRecord<String, byte[]> record : records) {
                    if (key.equals(record.key()) && record.value() != null && record.value().length > 0) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private String status(UUID transactionId) {
        return jdbc.queryForObject("select status from transactions where uid = ?",
                String.class, transactionId);
    }

    private void sendStatus(UUID transactionId, PaymentStatus status, int amount, String reason) throws Exception {
        Map<String, Object> props = new HashMap<>();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, embeddedKafka.getBrokersAsString());
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, AvroKafkaSerializer.class);
        props.put("apicurio.registry.url", registryUrl());
        props.put("apicurio.registry.artifact-resolver-strategy",
                "io.apicurio.registry.serde.strategy.TopicIdStrategy");
        props.put("apicurio.registry.auto-register", "true");
        props.put("apicurio.registry.auto-register.if-exists", "RETURN_OR_UPDATE");
        try (KafkaProducer<String, Object> producer = new KafkaProducer<>(props)) {
            PaymentStatusUpdated event = PaymentStatusUpdated.newBuilder()
                    .setTransactionId(transactionId.toString())
                    .setStatus(status)
                    .setAmount(String.valueOf(amount))
                    .setFailureReason(reason)
                    .build();
            producer.send(new ProducerRecord<>("payment.status.updated", transactionId.toString(), event))
                    .get(10, TimeUnit.SECONDS);
        }
    }
}
