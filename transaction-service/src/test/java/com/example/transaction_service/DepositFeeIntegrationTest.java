package com.example.transaction_service;

import com.example.transaction_service.messaging.avro.PaymentStatus;
import com.example.transaction_service.messaging.avro.PaymentStatusUpdated;
import io.apicurio.registry.serde.avro.AvroKafkaSerializer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Комиссия депозита удерживается из суммы: init → total = amount - fee, зачисление — нетто. */
@SpringBootTest
@AutoConfigureMockMvc
@EmbeddedKafka(partitions = 1, topics = {
        "payment.status.updated", "payment.status.updated.dlt", "transaction.status.changed"
})
@TestPropertySource(properties = {
        "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
        "app.outbox.publish-delay-ms=3600000",
        "app.transfer-recovery.delay-ms=3600000",
        "app.transfer-recovery.initial-delay-ms=3600000",
        "app.sharding.enabled=false",
        "app.security.enabled=false",
        "app.fee.deposit-rate=0.01",
        "spring.flyway.enabled=true",
        "logging.level.root=WARN"
})
@Import(OpenSecurityTestConfig.class)
@DisplayName("transaction-service: комиссия депозита при ненулевой ставке")
class DepositFeeIntegrationTest {

    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");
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
        registry.add("spring.kafka.properties.apicurio.registry.url", DepositFeeIntegrationTest::registryUrl);
        registry.add("app.schema-registry.url", DepositFeeIntegrationTest::registryUrl);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ObjectMapper json;

    @Autowired
    private EmbeddedKafkaBroker embeddedKafka;

    @Test
    @DisplayName("ставка 1%: init totalAmount=99, после SUCCESS зачисляется 99")
    void depositFeeIsWithheldFromAmount() throws Exception {
        UUID userUid = UUID.randomUUID();
        UUID typeUid = jdbc.queryForObject(
                "select uid from wallet_types where currency_code = 'USD' limit 1", UUID.class);

        String walletBody = mockMvc.perform(post("/api/v1/wallets")
                        .header("X-User-Uid", userUid.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "walletTypeUid", typeUid.toString(),
                                "userUid", userUid.toString()))))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        UUID walletUid = UUID.fromString(json.readTree(walletBody).get("uid").asString());

        mockMvc.perform(post("/api/v1/transactions/deposit/init")
                        .header("X-User-Uid", userUid.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("walletUid", walletUid.toString(), "amount", 100))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fee").value("1.00"))
                .andExpect(jsonPath("$.totalAmount").value("99.00"));

        String confirmBody = mockMvc.perform(post("/api/v1/transactions/deposit/confirm")
                        .header("X-User-Uid", userUid.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "walletUid", walletUid.toString(),
                                "amount", 100,
                                "idempotencyKey", "dep-fee-key-00000001"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.fee").value("1.00"))
                .andReturn().getResponse().getContentAsString();
        UUID transactionId = UUID.fromString(json.readTree(confirmBody).get("transactionId").asString());

        sendStatus(transactionId, PaymentStatus.SUCCESS, 100, null);
        for (int i = 0; i < 100; i++) {
            String status = jdbc.queryForObject("select status from transactions where uid = ?",
                    String.class, transactionId);
            if ("COMPLETED".equals(status)) {
                break;
            }
            Thread.sleep(100);
        }

        assertThat(jdbc.queryForObject("select status from transactions where uid = ?", String.class, transactionId))
                .isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("select balance from wallets where uid = ?", BigDecimal.class, walletUid))
                .isEqualByComparingTo("99.00");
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
