package com.example.transaction_service;

import com.example.transaction_service.messaging.OutboxPublisher;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.kafka.annotation.KafkaListener;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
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
import org.springframework.test.web.servlet.MvcResult;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import com.example.transaction_service.messaging.avro.PaymentStatus;
import com.example.transaction_service.messaging.avro.PaymentStatusUpdated;
import io.apicurio.registry.serde.avro.AvroKafkaSerializer;
import java.time.Duration;
import java.util.HashMap;
import java.util.Properties;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Интеграционные проверки transaction-service на реальном PostgreSQL (Testcontainers)
 * и встроенном Kafka. HTTP-слой прогоняется через MockMvc, Kafka-финализация — через
 * настоящие produce/consume.
 */
@SpringBootTest
@AutoConfigureMockMvc
@EmbeddedKafka(partitions = 1, topics = {
        "deposit.requested",
        "withdrawal.requested",
        "payment.status.updated",
        "payment.status.updated.dlt",
        "transaction.status.changed"
})
@TestPropertySource(properties = {
        // Bootstrap embedded Kafka
        "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
        // Планировщик outbox отключаем: публикуем вручную, чтобы тест был детерминированным
        "app.outbox.publish-delay-ms=3600000",
        "app.sharding.enabled=false",
        "app.security.enabled=false",
        "spring.flyway.enabled=true",
        "logging.level.root=WARN",
        "logging.level.com.example.transaction_service=INFO"
})
@Import({OpenSecurityTestConfig.class, TransactionServiceIntegrationTest.TraceCaptureConfig.class})
@DisplayName("transaction-service: кошельки, init/confirm/status, Kafka-финализация")
class TransactionServiceIntegrationTest {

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
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.kafka.properties.apicurio.registry.url", TransactionServiceIntegrationTest::registryUrl);
        registry.add("app.schema-registry.url", TransactionServiceIntegrationTest::registryUrl);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ObjectMapper json;

    @Autowired
    private OutboxPublisher outboxPublisher;

    @Autowired
    private EmbeddedKafkaBroker embeddedKafka;

    @Autowired
    private com.example.transaction_service.service.TransferRecoveryJob transferRecoveryJob;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private Tracer tracer;

    // ------------------------------------------------------------ wallets

    @Test
    @DisplayName("кошелёк: создание, чтение по uid и по пользователю")
    void createsAndReadsWallet() throws Exception {
        UUID userUid = UUID.randomUUID();
        UUID walletUid = createWallet(userUid, "USD");

        mockMvc.perform(get("/api/v1/wallets/{uid}", walletUid)
                        .header("X-User-Uid", userUid.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.uid").value(walletUid.toString()))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.balance").value("0"));

        mockMvc.perform(get("/api/v1/wallets/user/{uid}", userUid)
                        .header("X-User-Uid", userUid.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalItems").value(1))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].uid").value(walletUid.toString()));
    }

    @Test
    @DisplayName("неизвестный кошелёк → 404")
    void walletNotFound() throws Exception {
        mockMvc.perform(get("/api/v1/wallets/{uid}", UUID.randomUUID())
                        .header("X-User-Uid", UUID.randomUUID().toString()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("WALLET_NOT_FOUND"));
    }

    // ------------------------------------------------------- deposit init

    @Test
    @DisplayName("deposit init: расчёт условий и полное отсутствие записи в БД")
    void depositInitDoesNotWriteAnything() throws Exception {
        UUID userUid = UUID.randomUUID();
        UUID walletUid = createWallet(userUid, "USD");
        long before = count("select count(*) from transactions");

        mockMvc.perform(post("/api/v1/transactions/deposit/init")
                        .header("X-User-Uid", userUid.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("walletUid", walletUid.toString(), "amount", 100))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.type").value("DEPOSIT"))
                .andExpect(jsonPath("$.fee").value("0.00"))
                .andExpect(jsonPath("$.totalAmount").value("100.00"))
                .andExpect(jsonPath("$.available").value(true));

        assertThat(count("select count(*) from transactions")).isEqualTo(before);
    }

    // ----------------------------------------------- deposit confirm/async

    @Test
    @DisplayName("deposit confirm → PENDING + outbox, затем Kafka → COMPLETED и зачисление")
    void depositConfirmIsFinalizedThroughKafka() throws Exception {
        UUID userUid = UUID.randomUUID();
        UUID walletUid = createWallet(userUid, "USD");
        UUID transactionId = confirmDeposit(userUid, walletUid, 100, "dep-key-00000001");

        // confirm создаёт PENDING и outbox в одной транзакции, баланс не меняется
        assertThat(string("select status from transactions where uid = ?", transactionId)).isEqualTo("PENDING");
        assertThat(balance(walletUid)).isEqualByComparingTo("0");
        assertThat(count("select count(*) from outbox_events where sent_at is null")).isGreaterThanOrEqualTo(1);

        // OutboxPublisher публикует событие и ставит sent_at
        outboxPublisher.publish();
        assertThat(count("select count(*) from outbox_events where aggregate_id = ? and sent_at is not null",
                transactionId)).isGreaterThanOrEqualTo(1);

        // Внешний обработчик сообщает об успехе (Avro, общая тема)
        sendPaymentStatus(transactionId, PaymentStatus.SUCCESS, 100, null);

        awaitStatus(transactionId, "COMPLETED");
        assertThat(balance(walletUid)).isEqualByComparingTo("100");
    }

    @Test
    @DisplayName("повтор DepositCompleted не зачисляет деньги второй раз")
    void repeatedDepositResultIsIdempotent() throws Exception {
        UUID userUid = UUID.randomUUID();
        UUID walletUid = createWallet(userUid, "USD");
        UUID transactionId = confirmDeposit(userUid, walletUid, 70, "dep-key-00000002");

        sendPaymentStatus(transactionId, PaymentStatus.SUCCESS, 70, null);
        awaitStatus(transactionId, "COMPLETED");
        sendPaymentStatus(transactionId, PaymentStatus.SUCCESS, 70, null);
        Thread.sleep(1000);

        assertThat(balance(walletUid)).isEqualByComparingTo("70");
    }

    // --------------------------------------------------- withdrawal flows

    @Test
    @DisplayName("withdrawal confirm списывает средства, WithdrawalCompleted оставляет их списанными")
    void withdrawalSuccess() throws Exception {
        UUID userUid = UUID.randomUUID();
        UUID walletUid = createWallet(userUid, "USD");
        jdbc.update("update wallets set balance = 200 where uid = ?", walletUid);

        UUID transactionId = confirmWithdrawal(userUid, walletUid, 50, "wd-key-000000003");
        assertThat(balance(walletUid)).isEqualByComparingTo("149.50"); // 200 - (50 + 0.50)
        assertThat(string("select status from transactions where uid = ?", transactionId)).isEqualTo("PENDING");

        outboxPublisher.publish();
        sendPaymentStatus(transactionId, PaymentStatus.SUCCESS, 50, null);

        awaitStatus(transactionId, "COMPLETED");
        assertThat(balance(walletUid)).isEqualByComparingTo("149.50");
    }

    @Test
    @DisplayName("WithdrawalFailed возвращает списанные деньги и переводит операцию в FAILED")
    void withdrawalFailureRefunds() throws Exception {
        UUID userUid = UUID.randomUUID();
        UUID walletUid = createWallet(userUid, "USD");
        jdbc.update("update wallets set balance = 200 where uid = ?", walletUid);

        UUID transactionId = confirmWithdrawal(userUid, walletUid, 50, "wd-key-000000004");
        assertThat(balance(walletUid)).isEqualByComparingTo("149.50");

        sendPaymentStatus(transactionId, PaymentStatus.FAILED, 50, "INSUFFICIENT_FUNDS_EXTERNAL");

        awaitStatus(transactionId, "FAILED");
        assertThat(balance(walletUid)).isEqualByComparingTo("200");
        assertThat(string("select failure_reason from transactions where uid = ?", transactionId))
                .isEqualTo("INSUFFICIENT_FUNDS_EXTERNAL");
    }

    @Test
    @DisplayName("withdrawal при недостатке средств → 409 и баланс не меняется")
    void withdrawalWithoutFundsIsRejected() throws Exception {
        UUID userUid = UUID.randomUUID();
        UUID walletUid = createWallet(userUid, "USD");

        mockMvc.perform(post("/api/v1/transactions/withdrawal/confirm")
                        .header("X-User-Uid", userUid.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "walletUid", walletUid.toString(),
                                "amount", 50,
                                "idempotencyKey", "wd-nofunds-00000001"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INSUFFICIENT_FUNDS"));

        assertThat(balance(walletUid)).isEqualByComparingTo("0");
        assertThat(count("select count(*) from transactions where wallet_uid = ?", walletUid)).isZero();
    }

    // ------------------------------------------------------------- transfer

    @Test
    @DisplayName("transfer синхронный: TRANSFER_OUT + TRANSFER_IN в одной XA-транзакции")
    void transferIsSynchronous() throws Exception {
        UUID sourceOwner = UUID.randomUUID();
        UUID targetOwner = UUID.randomUUID();
        UUID source = createWallet(sourceOwner, "USD");
        UUID target = createWallet(targetOwner, "USD");
        jdbc.update("update wallets set balance = 500 where uid = ?", source);

        String response = mockMvc.perform(post("/api/v1/transactions/transfer/confirm")
                        .header("X-User-Uid", sourceOwner.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "walletUid", source.toString(),
                                "targetWalletUid", target.toString(),
                                "amount", 100,
                                "idempotencyKey", "tr-key-00000000001"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.type").value("TRANSFER"))
                .andReturn().getResponse().getContentAsString();

        UUID transactionId = UUID.fromString(json.readTree(response).get("transactionId").asString());

        assertThat(balance(source)).isEqualByComparingTo("399.50");   // 500 - (100 + 0.5%)
        assertThat(balance(target)).isEqualByComparingTo("100");

        // Две ноги: OUT у источника (с комиссией), IN у получателя (без комиссии).
        assertThat(string("select type from transactions where uid = ?", transactionId))
                .isEqualTo("TRANSFER_OUT");
        assertThat(count("""
                select count(*) from transactions
                where group_uid = ? and type = 'TRANSFER_IN' and user_uid = ? and status = 'COMPLETED'
                """, transactionId, targetOwner)).isEqualTo(1);
        assertThat(count("""
                select count(*) from transactions
                where group_uid = ? and type = 'TRANSFER_OUT' and user_uid = ? and status = 'COMPLETED'
                """, transactionId, sourceOwner)).isEqualTo(1);

        // Kafka в transfer не участвует — outbox пуст
        assertThat(count("select count(*) from outbox_events where aggregate_id = ?", transactionId)).isZero();
    }

    @Test
    @DisplayName("recovery-джоб: окончательный отказ (нет кошелька получателя) — возврат один раз")
    void recoveryJobCompensatesOrphanOutLeg() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID walletUid = createWallet(owner, "USD");
        UUID groupUid = UUID.randomUUID();
        double recoveredBefore = recoveredCount("TRANSFER_OUT");

        // Сиротская PENDING-нога: списали 100 + 1, парной IN нет.
        jdbc.update("""
                insert into transactions (uid, created_at, modified_at, user_uid, wallet_uid,
                                          amount, type, status, fee, group_uid)
                values (?, now(), now(), ?, ?, 100, 'TRANSFER_OUT', 'PENDING', 1, ?)
                """, UUID.randomUUID(), owner, walletUid, groupUid);
        jdbc.update("update wallets set balance = 399 where uid = ?", walletUid);

        transferRecoveryJob.recover();
        assertThat(balance(walletUid)).isEqualByComparingTo("500"); // 399 + 100 + 1
        assertThat(string("""
                select status from transactions
                where group_uid = ? and type = 'TRANSFER_OUT'
                """, groupUid)).isEqualTo("FAILED");
        assertThat(string("""
                select failure_reason from transactions
                where group_uid = ? and type = 'TRANSFER_OUT'
                """, groupUid)).contains("TRANSFER_RECOVERY");

        // Повторный запуск не должен второй раз менять баланс.
        transferRecoveryJob.recover();
        assertThat(balance(walletUid)).isEqualByComparingTo("500");
        assertThat(recoveredCount("TRANSFER_OUT")).isEqualTo(recoveredBefore + 1);
    }

    // ---------------------------------------------------------- idempotency

    @Test
    @DisplayName("короткий Idempotency-Key → 400")
    void shortIdempotencyKeyIs400() throws Exception {
        UUID userUid = UUID.randomUUID();
        UUID walletUid = createWallet(userUid, "USD");

        mockMvc.perform(post("/api/v1/transactions/deposit/confirm")
                        .header("X-User-Uid", userUid.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "walletUid", walletUid.toString(),
                                "amount", 100,
                                "idempotencyKey", "short"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.idempotencyKey").exists());
    }

    @Test
    @DisplayName("повторный confirm с тем же ключом, но другим телом → 409 IDEMPOTENCY_KEY_REUSED")
    void reusedKeyWithDifferentBodyIs409() throws Exception {
        UUID userUid = UUID.randomUUID();
        UUID walletUid = createWallet(userUid, "USD");

        confirmDeposit(userUid, walletUid, 100, "same-key-987654321");

        mockMvc.perform(post("/api/v1/transactions/deposit/confirm")
                        .header("X-User-Uid", userUid.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "walletUid", walletUid.toString(),
                                "amount", 500,
                                "idempotencyKey", "same-key-987654321"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
    }

    @Test
    @DisplayName("повторный confirm с тем же Idempotency-Key не создаёт вторую операцию")
    void repeatedConfirmIsIdempotent() throws Exception {
        UUID userUid = UUID.randomUUID();
        UUID walletUid = createWallet(userUid, "USD");

        UUID first = confirmDeposit(userUid, walletUid, 100, "same-key-123456789");
        UUID second = confirmDeposit(userUid, walletUid, 100, "same-key-123456789");

        assertThat(second).isEqualTo(first);
        assertThat(count("select count(*) from transactions where idempotency_key = ?", "same-key-123456789")).isEqualTo(1);
    }

    // --------------------------------------------------------------- status

    @Test
    @DisplayName("статус: 200 для существующей операции и 404 для неизвестной")
    void returnsStatus() throws Exception {
        UUID userUid = UUID.randomUUID();
        UUID walletUid = createWallet(userUid, "USD");
        UUID transactionId = confirmDeposit(userUid, walletUid, 10, "status-key-0000001");

        mockMvc.perform(get("/api/v1/transactions/{id}/status", transactionId)
                        .header("X-User-Uid", userUid.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.type").value("DEPOSIT"));

        mockMvc.perform(get("/api/v1/transactions/{id}/status", UUID.randomUUID())
                        .header("X-User-Uid", userUid.toString()))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("поиск транзакций по фильтру пользователя")
    void searchesTransactions() throws Exception {
        UUID userUid = UUID.randomUUID();
        UUID walletUid = createWallet(userUid, "USD");
        confirmDeposit(userUid, walletUid, 10, "search-key-0000001");

        mockMvc.perform(get("/api/v1/transactions").param("userUid", userUid.toString())
                        .header("X-User-Uid", userUid.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalItems").value(1))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].userUid").value(userUid.toString()));
    }

    @Test
    @DisplayName("wallet-types отдаёт справочник типов кошельков")
    void walletTypesAreListed() throws Exception {
        mockMvc.perform(get("/api/v1/wallet-types")
                        .header("X-User-Uid", UUID.randomUUID().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalItems").isNumber())
                .andExpect(jsonPath("$.items.length()").value(org.hamcrest.Matchers.greaterThan(0)))
                .andExpect(jsonPath("$.items[0].currencyCode").isNotEmpty());
    }

    @Test
    @DisplayName("отмена PENDING вывода возвращает сумму с комиссией, статус FAILED с причиной CANCELLED")
    void cancelWithdrawalRefunds() throws Exception {
        UUID userUid = UUID.randomUUID();
        UUID walletUid = createWallet(userUid, "USD");
        jdbc.update("update wallets set balance = 200 where uid = ?", walletUid);

        UUID transactionId = confirmWithdrawal(userUid, walletUid, 50, "cancel-key-00000001");
        assertThat(balance(walletUid)).isEqualByComparingTo("149.50");

        mockMvc.perform(post("/api/v1/transactions/{id}/cancel", transactionId)
                        .header("X-User-Uid", userUid.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.failureReason").value("CANCELLED"));

        assertThat(balance(walletUid)).isEqualByComparingTo("200");
        assertThat(count("""
                select count(*) from outbox_events
                where aggregate_id = ? and topic = 'transaction.status.changed'
                """, transactionId)).isEqualTo(1);
    }

    @Test
    @DisplayName("отмена завершённой операции → 409")
    void cancelCompletedIs409() throws Exception {
        UUID userUid = UUID.randomUUID();
        UUID walletUid = createWallet(userUid, "USD");

        UUID transactionId = confirmDeposit(userUid, walletUid, 10, "cancel-key-00000002");
        sendPaymentStatus(transactionId, PaymentStatus.SUCCESS, 10, null);
        awaitStatus(transactionId, "COMPLETED");

        mockMvc.perform(post("/api/v1/transactions/{id}/cancel", transactionId)
                        .header("X-User-Uid", userUid.toString()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TRANSACTION_NOT_CANCELLABLE"));
    }

    @Test
    @DisplayName("чужой ресурс → 404: кошелёк, init и статус под другим userUid")
    void foreignUserGetsNotFound() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        UUID walletUid = createWallet(owner, "USD");
        UUID transactionId = confirmDeposit(owner, walletUid, 50, "foreign-key-0000001");

        mockMvc.perform(get("/api/v1/wallets/{uid}", walletUid)
                        .header("X-User-Uid", other.toString()))
                .andExpect(status().isNotFound());

        mockMvc.perform(post("/api/v1/transactions/deposit/init")
                        .header("X-User-Uid", other.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "walletUid", walletUid.toString(), "amount", 10))))
                .andExpect(status().isNotFound());

        mockMvc.perform(get("/api/v1/transactions/{id}/status", transactionId)
                        .header("X-User-Uid", other.toString()))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("запрос на /api/** без X-User-Uid → 400")
    void missingUserUidHeaderIsRejected() throws Exception {
        mockMvc.perform(get("/api/v1/wallets/{uid}", UUID.randomUUID()))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("два одновременных cancel: один 200, второй 409, возврат и событие один раз")
    void twoConcurrentCancelsRefundOnce() throws Exception {
        UUID userUid = UUID.randomUUID();
        UUID walletUid = createWallet(userUid, "USD");
        jdbc.update("update wallets set balance = 200 where uid = ?", walletUid);
        UUID transactionId = confirmWithdrawal(userUid, walletUid, 50, "cancel-race-00000001");
        assertThat(balance(walletUid)).isEqualByComparingTo("149.50");

        Callable<MvcResult> cancel = () -> mockMvc.perform(
                        post("/api/v1/transactions/{id}/cancel", transactionId)
                                .header("X-User-Uid", userUid.toString()))
                .andReturn();
        List<MvcResult> results = runConcurrently(cancel, cancel);

        List<Integer> statuses = results.stream().map(r -> r.getResponse().getStatus()).sorted().toList();
        assertThat(statuses).containsExactly(200, 409);
        MvcResult conflict = results.stream().filter(r -> r.getResponse().getStatus() == 409).findFirst().orElseThrow();
        assertThat(json.readTree(conflict.getResponse().getContentAsString()).get("code").asString())
                .isEqualTo("TRANSACTION_NOT_CANCELLABLE");

        assertThat(balance(walletUid)).isEqualByComparingTo("200");
        assertThat(string("select status from transactions where uid = ?", transactionId)).isEqualTo("FAILED");
        assertThat(string("select failure_reason from transactions where uid = ?", transactionId)).isEqualTo("CANCELLED");
        assertThat(count("""
                select count(*) from outbox_events
                where aggregate_id = ? and topic = 'transaction.status.changed'
                """, transactionId)).isEqualTo(1);
    }

    @Test
    @DisplayName("гонка cancel с SUCCESS: один терминальный исход, баланс и одно событие")
    void cancelRacesWithSuccessFinalization() throws Exception {
        UUID userUid = UUID.randomUUID();
        UUID walletUid = createWallet(userUid, "USD");
        jdbc.update("update wallets set balance = 200 where uid = ?", walletUid);
        UUID transactionId = confirmWithdrawal(userUid, walletUid, 50, "cancel-success-race1");

        Callable<MvcResult> cancel = () -> mockMvc.perform(
                        post("/api/v1/transactions/{id}/cancel", transactionId)
                                .header("X-User-Uid", userUid.toString()))
                .andReturn();
        Callable<MvcResult> success = () -> {
            sendPaymentStatus(transactionId, PaymentStatus.SUCCESS, 50, null);
            return null;
        };
        List<MvcResult> results = runConcurrently(cancel, success);
        MvcResult cancelResult = results.get(0);
        assertThat(cancelResult.getResponse().getStatus()).isIn(200, 409);

        // Ждём, пока позднее событие SUCCESS (если отмена успела раньше) будет пропущено.
        Thread.sleep(800);

        String status = string("select status from transactions where uid = ?", transactionId);
        String reason = string("select failure_reason from transactions where uid = ?", transactionId);
        if ("COMPLETED".equals(status)) {
            assertThat(balance(walletUid)).isEqualByComparingTo("149.50");
            assertThat(cancelResult.getResponse().getStatus()).isEqualTo(409);
        } else {
            assertThat(status).isEqualTo("FAILED");
            assertThat(reason).isEqualTo("CANCELLED");
            assertThat(balance(walletUid)).isEqualByComparingTo("200");
        }
        assertThat(count("""
                select count(*) from outbox_events
                where aggregate_id = ? and topic = 'transaction.status.changed'
                """, transactionId)).isEqualTo(1);
    }

    @Test
    @DisplayName("сумма с третьим знаком после точки → 400 на init и confirm, баланс не меняется")
    void amountWithThreeDecimalsIsRejected() throws Exception {
        UUID userUid = UUID.randomUUID();
        UUID walletUid = createWallet(userUid, "USD");
        jdbc.update("update wallets set balance = 100 where uid = ?", walletUid);

        mockMvc.perform(post("/api/v1/transactions/withdrawal/init")
                        .header("X-User-Uid", userUid.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "walletUid", walletUid.toString(), "amount", new java.math.BigDecimal("1.001")))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.amount").exists());

        mockMvc.perform(post("/api/v1/transactions/withdrawal/confirm")
                        .header("X-User-Uid", userUid.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "walletUid", walletUid.toString(),
                                "amount", new java.math.BigDecimal("1.001"),
                                "idempotencyKey", "scale-key-00000001"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.amount").exists());

        assertThat(balance(walletUid)).isEqualByComparingTo("100");
        assertThat(count("select count(*) from transactions where wallet_uid = ?", walletUid)).isZero();
    }

    @Test
    @DisplayName("recovery: неактивный получатель — окончательный отказ, возврат с комиссией один раз")
    void recoveryRefundsOnceWhenTargetWalletInactive() throws Exception {
        UUID sourceOwner = UUID.randomUUID();
        UUID targetOwner = UUID.randomUUID();
        UUID sourceWallet = createWallet(sourceOwner, "USD");
        UUID targetWallet = createWallet(targetOwner, "USD");
        jdbc.update("update wallets set balance = 399 where uid = ?", sourceWallet);
        jdbc.update("update wallets set status = 'ARCHIVED' where uid = ?", targetWallet);
        UUID groupUid = UUID.randomUUID();

        jdbc.update("""
                insert into transactions (uid, created_at, modified_at, user_uid, wallet_uid,
                                          amount, type, status, fee, group_uid, target_wallet_uid)
                values (?, now(), now(), ?, ?, 100, 'TRANSFER_OUT', 'PENDING', 1, ?, ?)
                """, UUID.randomUUID(), sourceOwner, sourceWallet, groupUid, targetWallet);
        double before = recoveredCount("TRANSFER_OUT");

        transferRecoveryJob.recover();
        assertThat(balance(sourceWallet)).isEqualByComparingTo("500"); // 399 + 100 + 1
        assertThat(string("select status from transactions where group_uid = ?", groupUid)).isEqualTo("FAILED");
        assertThat(string("select failure_reason from transactions where group_uid = ?", groupUid))
                .contains("неактивен");
        assertThat(count("""
                select count(*) from transactions where group_uid = ? and type = 'TRANSFER_IN'
                """, groupUid)).isZero();

        // Второй запуск не должен вернуть деньги повторно.
        transferRecoveryJob.recover();
        assertThat(balance(sourceWallet)).isEqualByComparingTo("500");
        assertThat(count("select count(*) from transactions where group_uid = ?", groupUid)).isEqualTo(1);
        assertThat(recoveredCount("TRANSFER_OUT")).isEqualTo(before + 1);
    }

    @Test
    @DisplayName("paymentMethodId входит в хэш и сохраняется; другой способ с тем же ключом → 409")
    void paymentMethodIdIsPartOfIdempotency() throws Exception {
        UUID userUid = UUID.randomUUID();
        UUID walletUid = createWallet(userUid, "USD");
        jdbc.update("update wallets set balance = 200 where uid = ?", walletUid);
        String key = "pm-key-0000000001";

        String response = mockMvc.perform(post("/api/v1/transactions/withdrawal/confirm")
                        .header("X-User-Uid", userUid.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "walletUid", walletUid.toString(),
                                "amount", 50,
                                "idempotencyKey", key,
                                "paymentMethodId", 1))))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        UUID transactionId = UUID.fromString(json.readTree(response).get("transactionId").asString());

        assertThat(jdbc.queryForObject("select payment_method_id from transactions where uid = ?",
                Long.class, transactionId)).isEqualTo(1L);
        String payload = string("""
                select payload from outbox_events where aggregate_id = ? and topic = 'withdrawal.requested'
                """, transactionId);
        assertThat(payload).contains("\"destination\":\"paymentMethod:1\"");
        assertThat(balance(walletUid)).isEqualByComparingTo("149.50");

        mockMvc.perform(post("/api/v1/transactions/withdrawal/confirm")
                        .header("X-User-Uid", userUid.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "walletUid", walletUid.toString(),
                                "amount", 50,
                                "idempotencyKey", key,
                                "paymentMethodId", 2))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));

        assertThat(count("select count(*) from transactions where idempotency_key = ?", key)).isEqualTo(1);
        assertThat(balance(walletUid)).isEqualByComparingTo("149.50");
    }

    // ----------------------------------------------- новые проверки ревью

    @Test
    @DisplayName("повторный POST кошелька того же типа → 409 WALLET_ALREADY_EXISTS и одна запись")
    void duplicateWalletIsConflict() throws Exception {
        UUID userUid = UUID.randomUUID();
        UUID typeUid = jdbc.queryForObject(
                "select uid from wallet_types where currency_code = 'USD' limit 1", UUID.class);
        String body = json.writeValueAsString(Map.of(
                "walletTypeUid", typeUid.toString(), "userUid", userUid.toString()));

        mockMvc.perform(post("/api/v1/wallets")
                        .header("X-User-Uid", userUid.toString())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated());
        mockMvc.perform(post("/api/v1/wallets")
                        .header("X-User-Uid", userUid.toString())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("WALLET_ALREADY_EXISTS"));

        assertThat(count("select count(*) from wallets where user_uid = ? and wallet_type_uid = ?",
                userUid, typeUid)).isEqualTo(1);
    }

    @Test
    @DisplayName("две одновременные попытки создать кошелёк одного типа → одна запись")
    void concurrentWalletCreationLeavesOneRecord() throws Exception {
        UUID userUid = UUID.randomUUID();
        UUID typeUid = jdbc.queryForObject(
                "select uid from wallet_types where currency_code = 'USD' limit 1", UUID.class);
        String body = json.writeValueAsString(Map.of(
                "walletTypeUid", typeUid.toString(), "userUid", userUid.toString()));

        Callable<MvcResult> attempt = () -> mockMvc.perform(post("/api/v1/wallets")
                        .header("X-User-Uid", userUid.toString())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andReturn();
        List<MvcResult> results = runConcurrently(attempt, attempt);

        List<Integer> statuses = results.stream().map(r -> r.getResponse().getStatus()).sorted().toList();
        assertThat(statuses).containsExactly(201, 409);
        MvcResult conflict = results.stream().filter(r -> r.getResponse().getStatus() == 409).findFirst().orElseThrow();
        assertThat(json.readTree(conflict.getResponse().getContentAsString()).get("code").asString())
                .isEqualTo("WALLET_ALREADY_EXISTS");
        assertThat(count("select count(*) from wallets where user_uid = ? and wallet_type_uid = ?",
                userUid, typeUid)).isEqualTo(1);
    }

    @Test
    @DisplayName("два одинаковых вывода с одним ключом: оба 201, один ID, остаток 19.20")
    void concurrentIdenticalWithdrawalsAreIdempotent() throws Exception {
        UUID userUid = UUID.randomUUID();
        UUID walletUid = createWallet(userUid, "USD");
        jdbc.update("update wallets set balance = 100 where uid = ?", walletUid);
        String key = "wd-concurrent-000001";
        String body = json.writeValueAsString(Map.of(
                "walletUid", walletUid.toString(), "amount", 80, "idempotencyKey", key));

        Callable<MvcResult> attempt = () -> mockMvc.perform(post("/api/v1/transactions/withdrawal/confirm")
                        .header("X-User-Uid", userUid.toString())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andReturn();
        List<MvcResult> results = runConcurrently(attempt, attempt);

        for (MvcResult result : results) {
            assertThat(result.getResponse().getStatus()).isEqualTo(201);
        }
        UUID firstId = UUID.fromString(json.readTree(
                results.get(0).getResponse().getContentAsString()).get("transactionId").asString());
        UUID secondId = UUID.fromString(json.readTree(
                results.get(1).getResponse().getContentAsString()).get("transactionId").asString());
        assertThat(secondId).isEqualTo(firstId);
        assertThat(balance(walletUid)).isEqualByComparingTo("19.20");
        assertThat(count("select count(*) from transactions where idempotency_key = ?", key)).isEqualTo(1);
    }

    @Test
    @DisplayName("поиск по type=TRANSFER находит ноги перевода с обеих сторон и totalItems")
    void searchByTransferFindsBothLegs() throws Exception {
        UUID sourceOwner = UUID.randomUUID();
        UUID targetOwner = UUID.randomUUID();
        UUID source = createWallet(sourceOwner, "USD");
        UUID target = createWallet(targetOwner, "USD");
        jdbc.update("update wallets set balance = 500 where uid = ?", source);

        String response = mockMvc.perform(post("/api/v1/transactions/transfer/confirm")
                        .header("X-User-Uid", sourceOwner.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "walletUid", source.toString(),
                                "targetWalletUid", target.toString(),
                                "amount", 100,
                                "idempotencyKey", "tr-search-00000001"))))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        UUID outLegId = UUID.fromString(json.readTree(response).get("transactionId").asString());
        UUID inLegId = jdbc.queryForObject("""
                select uid from transactions where group_uid = ? and type = 'TRANSFER_IN'
                """, UUID.class, outLegId);

        mockMvc.perform(get("/api/v1/transactions").param("type", "TRANSFER")
                        .header("X-User-Uid", sourceOwner.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalItems").value(1))
                .andExpect(jsonPath("$.items[0].transactionId").value(outLegId.toString()))
                .andExpect(jsonPath("$.items[0].type").value("TRANSFER"));

        mockMvc.perform(get("/api/v1/transactions").param("type", "TRANSFER")
                        .header("X-User-Uid", targetOwner.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalItems").value(1))
                .andExpect(jsonPath("$.items[0].transactionId").value(inLegId.toString()))
                .andExpect(jsonPath("$.items[0].type").value("TRANSFER"));
    }

    @Test
    @DisplayName("коды ошибок: CURRENCY_MISMATCH, RECIPIENT_NOT_FOUND, TRANSACTION_NOT_FOUND")
    void distinctErrorCodes() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID usd = createWallet(owner, "USD");
        UUID eur = createWallet(owner, "EUR");
        jdbc.update("update wallets set balance = 100 where uid = ?", usd);

        mockMvc.perform(post("/api/v1/transactions/transfer/confirm")
                        .header("X-User-Uid", owner.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "walletUid", usd.toString(),
                                "targetWalletUid", eur.toString(),
                                "amount", 10,
                                "idempotencyKey", "currency-mismatch-01"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CURRENCY_MISMATCH"));

        mockMvc.perform(post("/api/v1/transactions/transfer/confirm")
                        .header("X-User-Uid", owner.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "walletUid", usd.toString(),
                                "targetWalletUid", UUID.randomUUID().toString(),
                                "amount", 10,
                                "idempotencyKey", "recipient-missing-01"))))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RECIPIENT_NOT_FOUND"));

        mockMvc.perform(get("/api/v1/transactions/{id}/status", UUID.randomUUID())
                        .header("X-User-Uid", owner.toString()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("TRANSACTION_NOT_FOUND"));

        mockMvc.perform(post("/api/v1/transactions/{id}/cancel", UUID.randomUUID())
                        .header("X-User-Uid", owner.toString()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("TRANSACTION_NOT_FOUND"));
    }

    @Test
    @DisplayName("recovery-джоб: OUT PENDING без IN — доводит зачисление один раз, обе ноги COMPLETED")
    void recoveryCompletesTransferWithoutInLeg() throws Exception {
        UUID sourceOwner = UUID.randomUUID();
        UUID targetOwner = UUID.randomUUID();
        UUID sourceWallet = createWallet(sourceOwner, "USD");
        UUID targetWallet = createWallet(targetOwner, "USD");
        jdbc.update("update wallets set balance = 399 where uid = ?", sourceWallet);
        UUID groupUid = UUID.randomUUID();
        double recoveredBefore = recoveredCount("TRANSFER_OUT");

        jdbc.update("""
                insert into transactions (uid, created_at, modified_at, user_uid, wallet_uid,
                                          amount, type, status, fee, group_uid, target_wallet_uid)
                values (?, now(), now(), ?, ?, 100, 'TRANSFER_OUT', 'PENDING', 1, ?, ?)
                """, UUID.randomUUID(), sourceOwner, sourceWallet, groupUid, targetWallet);

        transferRecoveryJob.recover();

        assertThat(balance(sourceWallet)).isEqualByComparingTo("399"); // без возврата: перевод доведён
        assertThat(balance(targetWallet)).isEqualByComparingTo("100"); // зачисление один раз
        assertThat(string("select status from transactions where group_uid = ? and type = 'TRANSFER_OUT'",
                groupUid)).isEqualTo("COMPLETED");
        assertThat(count("""
                select count(*) from transactions
                where group_uid = ? and type = 'TRANSFER_IN' and status = 'COMPLETED'
                """, groupUid)).isEqualTo(1);

        transferRecoveryJob.recover();
        assertThat(balance(targetWallet)).isEqualByComparingTo("100");
        assertThat(count("select count(*) from transactions where group_uid = ?", groupUid)).isEqualTo(2);
        assertThat(recoveredCount("TRANSFER_OUT")).isEqualTo(recoveredBefore + 1);
    }

    @Test
    @DisplayName("recovery-джоб: зачисление прошло, OUT PENDING — обе ноги COMPLETED, кредит один раз")
    void recoveryCompletesPairAfterCredit() throws Exception {
        UUID sourceOwner = UUID.randomUUID();
        UUID targetOwner = UUID.randomUUID();
        UUID sourceWallet = createWallet(sourceOwner, "USD");
        UUID targetWallet = createWallet(targetOwner, "USD");
        jdbc.update("update wallets set balance = 399 where uid = ?", sourceWallet);
        jdbc.update("update wallets set balance = 100 where uid = ?", targetWallet);
        UUID groupUid = UUID.randomUUID();

        jdbc.update("""
                insert into transactions (uid, created_at, modified_at, user_uid, wallet_uid,
                                          amount, type, status, fee, group_uid, target_wallet_uid)
                values (?, now(), now(), ?, ?, 100, 'TRANSFER_OUT', 'PENDING', 1, ?, ?)
                """, UUID.randomUUID(), sourceOwner, sourceWallet, groupUid, targetWallet);
        jdbc.update("""
                insert into transactions (uid, created_at, modified_at, user_uid, wallet_uid,
                                          amount, type, status, fee, group_uid)
                values (?, now(), now(), ?, ?, 100, 'TRANSFER_IN', 'PENDING', 0, ?)
                """, UUID.randomUUID(), targetOwner, targetWallet, groupUid);

        transferRecoveryJob.recover();

        assertThat(count("""
                select count(*) from transactions
                where group_uid = ? and type = 'TRANSFER_OUT' and status = 'COMPLETED'
                """, groupUid)).isEqualTo(1);
        assertThat(count("""
                select count(*) from transactions
                where group_uid = ? and type = 'TRANSFER_IN' and status = 'COMPLETED'
                """, groupUid)).isEqualTo(1);
        assertThat(balance(sourceWallet)).isEqualByComparingTo("399");
        assertThat(balance(targetWallet)).isEqualByComparingTo("100");

        transferRecoveryJob.recover();
        assertThat(balance(targetWallet)).isEqualByComparingTo("100");
    }

    @Test
    @DisplayName("recovery-джоб: TRANSFER_IN без TRANSFER_OUT не списывает деньги")
    void recoveryDoesNotDebitOrphanInLeg() throws Exception {
        UUID targetOwner = UUID.randomUUID();
        UUID targetWallet = createWallet(targetOwner, "USD");
        UUID groupUid = UUID.randomUUID();
        jdbc.update("""
                insert into transactions (uid, created_at, modified_at, user_uid, wallet_uid,
                                          amount, type, status, fee, group_uid)
                values (?, now(), now(), ?, ?, 100, 'TRANSFER_IN', 'PENDING', 0, ?)
                """, UUID.randomUUID(), targetOwner, targetWallet, groupUid);
        jdbc.update("update wallets set balance = 100 where uid = ?", targetWallet);

        transferRecoveryJob.recover();

        assertThat(balance(targetWallet)).isEqualByComparingTo("100");
        assertThat(string("select status from transactions where group_uid = ?", groupUid)).isEqualTo("PENDING");
    }

    @Test
    @DisplayName("recovery-джоб не трогает завершённые ноги")
    void recoveryJobIgnoresCompletedLegs() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID walletUid = createWallet(owner, "USD");
        UUID groupUid = UUID.randomUUID();
        jdbc.update("""
                insert into transactions (uid, created_at, modified_at, user_uid, wallet_uid,
                                          amount, type, status, fee, group_uid)
                values (?, now(), now(), ?, ?, 100, 'TRANSFER_OUT', 'COMPLETED', 1, ?)
                """, UUID.randomUUID(), owner, walletUid, groupUid);
        jdbc.update("update wallets set balance = 399 where uid = ?", walletUid);

        transferRecoveryJob.recover();
        transferRecoveryJob.recover();

        assertThat(balance(walletUid)).isEqualByComparingTo("399");
        assertThat(string("select status from transactions where group_uid = ?", groupUid)).isEqualTo("COMPLETED");
    }

    @Test
    @DisplayName("параллельный recovery компенсирует один раз")
    void parallelRecoveryCompensatesOnce() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID walletUid = createWallet(owner, "USD");
        UUID groupUid = UUID.randomUUID();
        jdbc.update("""
                insert into transactions (uid, created_at, modified_at, user_uid, wallet_uid,
                                          amount, type, status, fee, group_uid)
                values (?, now(), now(), ?, ?, 100, 'TRANSFER_OUT', 'PENDING', 1, ?)
                """, UUID.randomUUID(), owner, walletUid, groupUid);
        jdbc.update("update wallets set balance = 399 where uid = ?", walletUid);
        double before = recoveredCount("TRANSFER_OUT");

        runConcurrently(() -> { transferRecoveryJob.recover(); return null; },
                () -> { transferRecoveryJob.recover(); return null; });

        assertThat(balance(walletUid)).isEqualByComparingTo("500");
        assertThat(recoveredCount("TRANSFER_OUT")).isEqualTo(before + 1);
    }

    @Test
    @DisplayName("метрики: повторная доставка duplicate и противоположный итог conflict")
    void skippedMetricsOnRepeatAndOpposite() throws Exception {
        UUID userUid = UUID.randomUUID();
        UUID walletUid = createWallet(userUid, "USD");
        UUID transactionId = confirmDeposit(userUid, walletUid, 60, "metric-key-00000001");
        double duplicatesBefore = skippedCount("duplicate");
        double conflictsBefore = skippedCount("conflict");

        sendPaymentStatus(transactionId, PaymentStatus.SUCCESS, 60, null);
        awaitStatus(transactionId, "COMPLETED");
        sendPaymentStatus(transactionId, PaymentStatus.SUCCESS, 60, null);
        awaitSkipped("duplicate", duplicatesBefore + 1);

        // Противоположный итог для завершённой операции: только conflict-метрика, баланс не меняется.
        sendPaymentStatus(transactionId, PaymentStatus.FAILED, 60, "LATE_FAILURE");
        awaitSkipped("conflict", conflictsBefore + 1);

        assertThat(balance(walletUid)).isEqualByComparingTo("60");
        assertThat(string("select status from transactions where uid = ?", transactionId)).isEqualTo("COMPLETED");
    }

    @Test
    @DisplayName("метрика DLT: неизвестная транзакция сразу уходит в DLT")
    void unknownTransactionGoesToDltWithMetric() throws Exception {
        UUID unknown = UUID.randomUUID();
        double dltBefore = dltCount("invalid_event");
        long started = System.currentTimeMillis();

        sendPaymentStatus(unknown, PaymentStatus.SUCCESS, 10, null);
        assertThat(awaitDltRecord(unknown.toString(), 10_000)).isTrue();
        long elapsed = System.currentTimeMillis() - started;
        // Неизвестная транзакция не ретраится: DLT заметно раньше паузы первой попытки (2с).
        assertThat(elapsed).isLessThan(1900);
        assertThat(dltCount("invalid_event")).isEqualTo(dltBefore + 1);
    }

    @Test
    @DisplayName("gauge outbox: размер неотправленной очереди растёт после confirm")
    void outboxUnsentGaugeReflectsQueue() throws Exception {
        double before = meterRegistry.get("transaction.outbox.unsent").gauge().value();
        UUID userUid = UUID.randomUUID();
        UUID walletUid = createWallet(userUid, "USD");
        confirmDeposit(userUid, walletUid, 10, "gauge-key-00000001");
        double after = meterRegistry.get("transaction.outbox.unsent").gauge().value();
        assertThat(after).isGreaterThanOrEqualTo(before + 1);
    }

    @Test
    @DisplayName("outbox: сохраняет полный W3C traceparent и публикует его заголовком")
    void outboxStoresFullTraceparentAndPublisherSendsHeader() throws Exception {
        UUID userUid = UUID.randomUUID();
        UUID walletUid = createWallet(userUid, "USD");
        Span span = tracer.nextSpan().name("outbox-trace-test").start();
        String traceId;
        try (Tracer.SpanInScope ignored = tracer.withSpan(span)) {
            traceId = span.context().traceId();
            confirmDeposit(userUid, walletUid, 10, "trace-key-00000001");
        } finally {
            span.end();
        }

        UUID transactionId = jdbc.queryForObject(
                "select uid from transactions where idempotency_key = ?", UUID.class, "trace-key-00000001");
        String stored = string("""
                select trace_context from outbox_events
                where aggregate_id = ? and topic = 'deposit.requested'
                """, transactionId);
        // Полный W3C traceparent: версия, traceId исходной трассы, spanId (дочерний/текущий) и flags.
        assertThat(stored).matches("00-" + traceId + "-[0-9a-f]{16}-(00|01)");

        outboxPublisher.publish();
        assertThat(awaitTraceparentHeader("deposit.requested", transactionId.toString(), 10_000))
                .isEqualTo(stored);
    }

    @Test
    @DisplayName("consumer продолжает трассу из traceparent: traceId и parent span сохраняются")
    void consumerContinuesTraceFromTraceparent() throws Exception {
        UUID transactionId = UUID.randomUUID();
        String traceId = "0123456789abcdef0123456789abcdef";
        String parentSpanId = "0123456789abcdef";
        String traceparent = "00-" + traceId + "-" + parentSpanId + "-01";

        sendPaymentStatus(transactionId, PaymentStatus.SUCCESS, 10, null, traceparent);

        long deadline = System.currentTimeMillis() + 10_000;
        String captured = null;
        while (System.currentTimeMillis() < deadline) {
            captured = TraceCaptureConfig.CAPTURED.get(transactionId.toString());
            if (captured != null) {
                break;
            }
            Thread.sleep(100);
        }
        assertThat(captured).isEqualTo(traceId + "|" + parentSpanId);
    }

    // -------------------------------------------------------------- helpers

    private List<MvcResult> runConcurrently(Callable<MvcResult> first, Callable<MvcResult> second) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        Callable<MvcResult> wrappedFirst = () -> {
            ready.countDown();
            start.await();
            return first.call();
        };
        Callable<MvcResult> wrappedSecond = () -> {
            ready.countDown();
            start.await();
            return second.call();
        };
        try {
            Future<MvcResult> f1 = pool.submit(wrappedFirst);
            Future<MvcResult> f2 = pool.submit(wrappedSecond);
            ready.await(5, TimeUnit.SECONDS);
            start.countDown();
            return java.util.Arrays.asList(f1.get(30, TimeUnit.SECONDS), f2.get(30, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    private void awaitSkipped(String reason, double expected) throws Exception {
        for (int attempt = 0; attempt < 100; attempt++) {
            if (skippedCount(reason) >= expected) {
                return;
            }
            Thread.sleep(100);
        }
        fail("метрика transaction.event.skipped{reason=" + reason + "} не достигла " + expected);
    }

    private double skippedCount(String reason) {
        var counter = meterRegistry.find("transaction.event.skipped").tag("reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }

    private double dltCount(String reason) {
        var counter = meterRegistry.find("transaction.event.dlt").tag("reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }

    private double recoveredCount(String leg) {
        var counter = meterRegistry.find("transaction.transfer.recovered").tag("leg", leg).counter();
        return counter == null ? 0 : counter.count();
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
                    if (key.equals(record.key())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    // -------------------------------------------------------------- helpers

    private UUID createWallet(UUID userUid, String currency) throws Exception {
        UUID typeUid = jdbc.queryForObject(
                "select uid from wallet_types where currency_code = ? limit 1", UUID.class, currency);

        String body = mockMvc.perform(post("/api/v1/wallets")
                        .header("X-User-Uid", userUid.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "walletTypeUid", typeUid.toString(),
                                "userUid", userUid.toString()))))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();

        return UUID.fromString(json.readTree(body).get("uid").asString());
    }

    private UUID confirmDeposit(UUID userUid, UUID walletUid, int amount, String idempotencyKey) throws Exception {
        String body = mockMvc.perform(post("/api/v1/transactions/deposit/confirm")
                        .header("X-User-Uid", userUid.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "walletUid", walletUid.toString(),
                                "amount", amount,
                                "idempotencyKey", idempotencyKey))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andReturn().getResponse().getContentAsString();

        return UUID.fromString(json.readTree(body).get("transactionId").asString());
    }

    private UUID confirmWithdrawal(UUID userUid, UUID walletUid, int amount, String idempotencyKey) throws Exception {
        String body = mockMvc.perform(post("/api/v1/transactions/withdrawal/confirm")
                        .header("X-User-Uid", userUid.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "walletUid", walletUid.toString(),
                                "amount", amount,
                                "idempotencyKey", idempotencyKey))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andReturn().getResponse().getContentAsString();

        return UUID.fromString(json.readTree(body).get("transactionId").asString());
    }

    /** Отправка PaymentStatusUpdated (Avro) в общую тему, как внешний провайдер. */
    private void sendPaymentStatus(UUID transactionId, PaymentStatus status, int amount, String failureReason)
            throws Exception {
        sendPaymentStatus(transactionId, status, amount, failureReason, null);
    }

    private void sendPaymentStatus(UUID transactionId, PaymentStatus status, int amount, String failureReason,
                                   String traceparent) throws Exception {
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
                    .setFailureReason(failureReason)
                    .build();
            ProducerRecord<String, Object> record =
                    new ProducerRecord<>("payment.status.updated", transactionId.toString(), event);
            if (traceparent != null) {
                record.headers().add("traceparent",
                        traceparent.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            producer.send(record).get(10, TimeUnit.SECONDS);
        }
    }

    private String awaitTraceparentHeader(String topic, String key, long timeoutMs) {
        Properties props = new Properties();
        props.put("bootstrap.servers", embeddedKafka.getBrokersAsString());
        props.put("group.id", "trace-header-test-" + UUID.randomUUID());
        props.put("auto.offset.reset", "earliest");
        props.put("key.deserializer", StringDeserializer.class.getName());
        props.put("value.deserializer", StringDeserializer.class.getName());
        long deadline = System.currentTimeMillis() + timeoutMs;
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            consumer.subscribe(List.of(topic));
            while (System.currentTimeMillis() < deadline) {
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(200));
                for (ConsumerRecord<String, String> record : records) {
                    if (key.equals(record.key()) && record.headers().lastHeader("traceparent") != null) {
                        return new String(record.headers().lastHeader("traceparent").value(),
                                java.nio.charset.StandardCharsets.UTF_8);
                    }
                }
            }
        }
        return null;
    }

    private void awaitStatus(UUID transactionId, String expected) throws Exception {
        for (int attempt = 0; attempt < 100; attempt++) {
            String status = string("select status from transactions where uid = ?", transactionId);
            if (expected.equals(status)) {
                return;
            }
            Thread.sleep(100);
        }
        fail("операция " + transactionId + " не перешла в статус " + expected);
    }

    private BigDecimal balance(UUID walletUid) {
        return jdbc.queryForObject("select balance from wallets where uid = ?", BigDecimal.class, walletUid);
    }

    private String string(String sql, Object... args) {
        return jdbc.queryForObject(sql, String.class, args);
    }

    private long count(String sql, Object... args) {
        Long value = jdbc.queryForObject(sql, Long.class, args);
        return value == null ? 0 : value;
    }

    @TestConfiguration
    static class TraceCaptureConfig {

        static final Map<String, String> CAPTURED = new ConcurrentHashMap<>();

        @Bean
        TraceCaptureListener traceCaptureListener(Tracer tracer) {
            return new TraceCaptureListener(tracer);
        }
    }

    static class TraceCaptureListener {

        private final Tracer tracer;

        TraceCaptureListener(Tracer tracer) {
            this.tracer = tracer;
        }

        @KafkaListener(topics = "payment.status.updated", groupId = "trace-capture-test",
                autoStartup = "${app.kafka.listener.auto-startup:true}")
        public void on(PaymentStatusUpdated event) {
            Span span = tracer.currentSpan();
            if (span != null && span.context() != null) {
                TraceCaptureConfig.CAPTURED.put(event.getTransactionId().toString(),
                        span.context().traceId() + "|" + span.context().parentId());
            }
        }
    }
}
