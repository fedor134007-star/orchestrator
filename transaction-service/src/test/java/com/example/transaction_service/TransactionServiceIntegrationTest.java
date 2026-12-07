package com.example.transaction_service;

import com.example.transaction_service.messaging.OutboxPublisher;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
        "deposit.completed",
        "withdrawal.requested",
        "withdrawal.completed",
        "withdrawal.failed"
})
@TestPropertySource(properties = {
        // Bootstrap embedded Kafka
        "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
        // Планировщик outbox отключаем: публикуем вручную, чтобы тест был детерминированным
        "app.outbox.publish-delay-ms=3600000",
        "app.sharding.enabled=false",
        "spring.flyway.enabled=true",
        "logging.level.root=WARN",
        "logging.level.com.example.transaction_service=INFO"
})
@DisplayName("transaction-service: кошельки, init/confirm/status, Kafka-финализация")
class TransactionServiceIntegrationTest {

    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

    static {
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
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
    private KafkaTemplate<?, ?> kafkaTemplate;

    // ------------------------------------------------------------ wallets

    @Test
    @DisplayName("кошелёк: создание, чтение по uid и по пользователю")
    void createsAndReadsWallet() throws Exception {
        UUID userUid = UUID.randomUUID();
        UUID walletUid = createWallet(userUid, "USD");

        mockMvc.perform(get("/api/v1/wallets/{uid}", walletUid))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.uid").value(walletUid.toString()))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.balance").value(0));

        mockMvc.perform(get("/api/v1/wallets/user/{uid}", userUid))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1));
    }

    @Test
    @DisplayName("неизвестный кошелёк → 404")
    void walletNotFound() throws Exception {
        mockMvc.perform(get("/api/v1/wallets/{uid}", UUID.randomUUID()))
                .andExpect(status().isNotFound());
    }

    // ------------------------------------------------------- deposit init

    @Test
    @DisplayName("deposit init: расчёт условий и полное отсутствие записи в БД")
    void depositInitDoesNotWriteAnything() throws Exception {
        UUID walletUid = createWallet(UUID.randomUUID(), "USD");
        long before = count("select count(*) from transactions");

        mockMvc.perform(post("/api/v1/transactions/deposit/init")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("walletUid", walletUid.toString(), "amount", 100))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.type").value("DEPOSIT"))
                .andExpect(jsonPath("$.fee").value(1.00))
                .andExpect(jsonPath("$.totalAmount").value(101.00))
                .andExpect(jsonPath("$.available").value(true));

        assertThat(count("select count(*) from transactions")).isEqualTo(before);
    }

    // ----------------------------------------------- deposit confirm/async

    @Test
    @DisplayName("deposit confirm → PENDING + outbox, затем Kafka → COMPLETED и зачисление")
    void depositConfirmIsFinalizedThroughKafka() throws Exception {
        UUID walletUid = createWallet(UUID.randomUUID(), "USD");
        UUID transactionId = confirmDeposit(walletUid, 100, "dep-1");

        // confirm создаёт PENDING и outbox в одной транзакции, баланс не меняется
        assertThat(string("select status from transactions where uid = ?", transactionId)).isEqualTo("PENDING");
        assertThat(balance(walletUid)).isEqualByComparingTo("0");
        assertThat(count("select count(*) from outbox_events where sent_at is null")).isGreaterThanOrEqualTo(1);

        // OutboxPublisher публикует событие и ставит sent_at
        outboxPublisher.publish();
        assertThat(count("select count(*) from outbox_events where aggregate_id = ? and sent_at is not null",
                transactionId)).isEqualTo(1);

        // Внешний обработчик сообщает об успехе
        send("deposit.completed", Map.of(
                "transactionId", transactionId.toString(),
                "status", "COMPLETED",
                "amount", 100));

        awaitStatus(transactionId, "COMPLETED");
        assertThat(balance(walletUid)).isEqualByComparingTo("100");
    }

    @Test
    @DisplayName("повтор DepositCompleted не зачисляет деньги второй раз")
    void repeatedDepositResultIsIdempotent() throws Exception {
        UUID walletUid = createWallet(UUID.randomUUID(), "USD");
        UUID transactionId = confirmDeposit(walletUid, 70, "dep-repeat");

        Map<String, Object> completed = Map.of(
                "transactionId", transactionId.toString(),
                "status", "COMPLETED",
                "amount", 70);

        send("deposit.completed", completed);
        awaitStatus(transactionId, "COMPLETED");
        send("deposit.completed", completed);
        Thread.sleep(1000);

        assertThat(balance(walletUid)).isEqualByComparingTo("70");
    }

    // --------------------------------------------------- withdrawal flows

    @Test
    @DisplayName("withdrawal confirm списывает средства, WithdrawalCompleted оставляет их списанными")
    void withdrawalSuccess() throws Exception {
        UUID walletUid = createWallet(UUID.randomUUID(), "USD");
        jdbc.update("update wallets set balance = 200 where uid = ?", walletUid);

        UUID transactionId = confirmWithdrawal(walletUid, 50, "wd-ok");
        assertThat(balance(walletUid)).isEqualByComparingTo("149.50"); // 200 - (50 + 0.50)
        assertThat(string("select status from transactions where uid = ?", transactionId)).isEqualTo("PENDING");

        outboxPublisher.publish();
        send("withdrawal.completed", Map.of(
                "transactionId", transactionId.toString(),
                "status", "COMPLETED",
                "amount", 50));

        awaitStatus(transactionId, "COMPLETED");
        assertThat(balance(walletUid)).isEqualByComparingTo("149.50");
    }

    @Test
    @DisplayName("WithdrawalFailed возвращает списанные деньги и переводит операцию в FAILED")
    void withdrawalFailureRefunds() throws Exception {
        UUID walletUid = createWallet(UUID.randomUUID(), "USD");
        jdbc.update("update wallets set balance = 200 where uid = ?", walletUid);

        UUID transactionId = confirmWithdrawal(walletUid, 50, "wd-fail");
        assertThat(balance(walletUid)).isEqualByComparingTo("149.50");

        send("withdrawal.failed", Map.of(
                "transactionId", transactionId.toString(),
                "status", "FAILED",
                "amount", 50,
                "failureReason", "INSUFFICIENT_FUNDS_EXTERNAL"));

        awaitStatus(transactionId, "FAILED");
        assertThat(balance(walletUid)).isEqualByComparingTo("200");
        assertThat(string("select failure_reason from transactions where uid = ?", transactionId))
                .isEqualTo("INSUFFICIENT_FUNDS_EXTERNAL");
    }

    @Test
    @DisplayName("withdrawal при недостатке средств → 409 и баланс не меняется")
    void withdrawalWithoutFundsIsRejected() throws Exception {
        UUID walletUid = createWallet(UUID.randomUUID(), "USD");

        mockMvc.perform(post("/api/v1/transactions/withdrawal/confirm")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "walletUid", walletUid.toString(),
                                "amount", 50))))
                .andExpect(status().isConflict());

        assertThat(balance(walletUid)).isEqualByComparingTo("0");
        assertThat(count("select count(*) from transactions where wallet_uid = ?", walletUid)).isZero();
    }

    // ------------------------------------------------------------- transfer

    @Test
    @DisplayName("transfer полностью синхронный: debit + credit + COMPLETED")
    void transferIsSynchronous() throws Exception {
        UUID source = createWallet(UUID.randomUUID(), "USD");
        UUID target = createWallet(UUID.randomUUID(), "USD");
        jdbc.update("update wallets set balance = 500 where uid = ?", source);

        String response = mockMvc.perform(post("/api/v1/transactions/transfer/confirm")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "walletUid", source.toString(),
                                "targetWalletUid", target.toString(),
                                "amount", 100,
                                "idempotencyKey", "tr-1"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andReturn().getResponse().getContentAsString();

        UUID transactionId = UUID.fromString(json.readTree(response).get("transactionId").asString());

        assertThat(balance(source)).isEqualByComparingTo("399");   // 500 - (100 + 1)
        assertThat(balance(target)).isEqualByComparingTo("100");
        assertThat(string("select status from transactions where uid = ?", transactionId)).isEqualTo("COMPLETED");
        // Kafka в transfer не участвует — outbox пуст
        assertThat(count("select count(*) from outbox_events where aggregate_id = ?", transactionId)).isZero();
    }

    // ---------------------------------------------------------- idempotency

    @Test
    @DisplayName("повторный confirm с тем же Idempotency-Key не создаёт вторую операцию")
    void repeatedConfirmIsIdempotent() throws Exception {
        UUID walletUid = createWallet(UUID.randomUUID(), "USD");

        UUID first = confirmDeposit(walletUid, 100, "same-key");
        UUID second = confirmDeposit(walletUid, 100, "same-key");

        assertThat(second).isEqualTo(first);
        assertThat(count("select count(*) from transactions where idempotency_key = ?", "same-key")).isEqualTo(1);
    }

    // --------------------------------------------------------------- status

    @Test
    @DisplayName("статус: 200 для существующей операции и 404 для неизвестной")
    void returnsStatus() throws Exception {
        UUID walletUid = createWallet(UUID.randomUUID(), "USD");
        UUID transactionId = confirmDeposit(walletUid, 10, "status-1");

        mockMvc.perform(get("/api/v1/transactions/{id}/status", transactionId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.type").value("DEPOSIT"));

        mockMvc.perform(get("/api/v1/transactions/{id}/status", UUID.randomUUID()))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("поиск транзакций по фильтру пользователя")
    void searchesTransactions() throws Exception {
        UUID userUid = UUID.randomUUID();
        UUID walletUid = createWallet(userUid, "USD");
        confirmDeposit(walletUid, 10, "search-1");

        mockMvc.perform(get("/api/v1/transactions").param("userUid", userUid.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].userUid").value(userUid.toString()));
    }

    // -------------------------------------------------------------- helpers

    private UUID createWallet(UUID userUid, String currency) throws Exception {
        UUID typeUid = jdbc.queryForObject(
                "select uid from wallet_types where currency_code = ? limit 1", UUID.class, currency);

        String body = mockMvc.perform(post("/api/v1/wallets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "walletTypeUid", typeUid.toString(),
                                "userUid", userUid.toString()))))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();

        return UUID.fromString(json.readTree(body).get("uid").asString());
    }

    private UUID confirmDeposit(UUID walletUid, int amount, String idempotencyKey) throws Exception {
        String body = mockMvc.perform(post("/api/v1/transactions/deposit/confirm")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "walletUid", walletUid.toString(),
                                "amount", amount,
                                "idempotencyKey", idempotencyKey))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andReturn().getResponse().getContentAsString();

        return UUID.fromString(json.readTree(body).get("transactionId").asString());
    }

    private UUID confirmWithdrawal(UUID walletUid, int amount, String idempotencyKey) throws Exception {
        String body = mockMvc.perform(post("/api/v1/transactions/withdrawal/confirm")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "walletUid", walletUid.toString(),
                                "amount", amount,
                                "idempotencyKey", idempotencyKey))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andReturn().getResponse().getContentAsString();

        return UUID.fromString(json.readTree(body).get("transactionId").asString());
    }

    private void send(String topic, Map<String, Object> payload) throws Exception {
        @SuppressWarnings("unchecked")
        var future = ((KafkaTemplate<Object, Object>) kafkaTemplate).send(topic, json.writeValueAsString(payload));
        future.get(5, TimeUnit.SECONDS);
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
}
