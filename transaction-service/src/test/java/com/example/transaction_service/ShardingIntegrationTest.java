package com.example.transaction_service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.postgresql.PostgreSQLContainer;
import com.example.transaction_service.exception.NotFoundException;
import com.example.transaction_service.service.WalletService;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Второй этап: интеграционные проверки с реальными двумя БД (ShardingSphere),
 * прямой сверкой размещения записей по шардам и восстановлением переводов
 * после сбоя на списании и на зачислении.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "app.sharding.enabled=true",
        "app.security.enabled=false",
        "spring.flyway.enabled=false",
        "app.outbox.publish-delay-ms=3600000",
        "app.transfer-recovery.delay-ms=3600000",
        "app.transfer-recovery.initial-delay-ms=3600000",
        "app.kafka.listener.auto-startup=false",
        "logging.level.root=WARN"
})
@Import(OpenSecurityTestConfig.class)
@DisplayName("transaction-service: шардирование на двух БД")
class ShardingIntegrationTest {

    static final PostgreSQLContainer SHARD0 = new PostgreSQLContainer("postgres:17");
    static final PostgreSQLContainer SHARD1 = new PostgreSQLContainer("postgres:17");

    static {
        SHARD0.start();
        SHARD1.start();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("app.shards.url0", SHARD0::getJdbcUrl);
        registry.add("app.shards.url1", SHARD1::getJdbcUrl);
        registry.add("app.shards.username", SHARD0::getUsername);
        registry.add("app.shards.password", SHARD0::getPassword);
        registry.add("spring.datasource.url", SHARD0::getJdbcUrl);
        registry.add("spring.datasource.username", SHARD0::getUsername);
        registry.add("spring.datasource.password", SHARD0::getPassword);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper json;

    @Autowired
    private com.example.transaction_service.service.TransferRecoveryJob transferRecoveryJob;

    @Autowired
    private WalletService walletService;

    private JdbcTemplate shard0;
    private JdbcTemplate shard1;

    private JdbcTemplate jdbc0() {
        if (shard0 == null) {
            shard0 = new JdbcTemplate(new DriverManagerDataSource(
                    SHARD0.getJdbcUrl(), SHARD0.getUsername(), SHARD0.getPassword()));
        }
        return shard0;
    }

    private JdbcTemplate jdbc1() {
        if (shard1 == null) {
            shard1 = new JdbcTemplate(new DriverManagerDataSource(
                    SHARD1.getJdbcUrl(), SHARD1.getUsername(), SHARD1.getPassword()));
        }
        return shard1;
    }

    private JdbcTemplate jdbcForShard(int shard) {
        return shard == 0 ? jdbc0() : jdbc1();
    }

    private static int shardIndexOf(UUID userUid) {
        // ShardingSphere INLINE-выражение user_uid.hashCode() получает java.util.UUID.
        return Math.abs(userUid.hashCode()) % 2;
    }

    private static UUID userOnShard(int shard) {
        UUID uid = UUID.randomUUID();
        while (shardIndexOf(uid) != shard) {
            uid = UUID.randomUUID();
        }
        return uid;
    }

    private record SeededWalletType(UUID uid, String currencyCode) {
    }

    /** Штатный справочник через API (broadcast-таблица, одинаковый на обоих шардах). */
    private List<SeededWalletType> walletTypesFromApi() throws Exception {
        String body = mockMvc.perform(get("/api/v1/wallet-types")
                        .header("X-User-Uid", UUID.randomUUID().toString()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        var items = json.readTree(body).get("items");
        List<SeededWalletType> result = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            var item = items.get(i);
            result.add(new SeededWalletType(
                    UUID.fromString(item.get("uid").asString()),
                    item.get("currencyCode").asString()));
        }
        return result;
    }

    private UUID usdTypeUid() throws Exception {
        return walletTypesFromApi().stream()
                .filter(t -> "USD".equals(t.currencyCode()))
                .findFirst()
                .orElseThrow()
                .uid();
    }

    @Test
    @DisplayName("штатный справочник: один тип на валюту; кошелёк создаётся по каждому типу")
    void createsWalletForEverySeededType() throws Exception {
        List<SeededWalletType> types = walletTypesFromApi();
        assertThat(types).extracting(SeededWalletType::currencyCode)
                .containsExactlyInAnyOrder("USD", "EUR", "RUB");

        UUID owner = userOnShard(0);
        for (SeededWalletType type : types) {
            createWalletViaApi(owner, type.uid());
        }

        assertThat(countOn(jdbc0(), "select count(*) from wallets where user_uid = ?", owner)).isEqualTo(3);
        assertThat(countOn(jdbc1(), "select count(*) from wallets where user_uid = ?", owner)).isZero();
        // Broadcast: GET не дублирует типы из двух шардов.
        assertThat(walletTypesFromApi()).hasSize(3);
    }

    private UUID createWalletViaApi(UUID owner, UUID walletTypeUid) throws Exception {
        String body = mockMvc.perform(post("/api/v1/wallets")
                        .header("X-User-Uid", owner.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "walletTypeUid", walletTypeUid.toString(),
                                "userUid", owner.toString()))))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return UUID.fromString(json.readTree(body).get("uid").asString());
    }

    private long countOn(JdbcTemplate jdbc, String sql, Object... args) {
        Long value = jdbc.queryForObject(sql, Long.class, args);
        return value == null ? 0 : value;
    }

    private void insertPendingLeg(JdbcTemplate jdbc, UUID owner, UUID wallet, String type,
                                  String groupUid, int amount, int fee) {
        jdbc.update("""
                insert into transactions (uid, created_at, modified_at, user_uid, wallet_uid,
                                          amount, type, status, fee, group_uid)
                values (?, now(), now(), ?, ?, ?, ?, 'PENDING', ?, ?)
                """, UUID.randomUUID(), owner, wallet, amount, type, fee, UUID.fromString(groupUid));
    }

    private void insertPendingOutLeg(JdbcTemplate jdbc, UUID owner, UUID wallet, UUID targetWallet,
                                     UUID groupUid, int amount, int fee) {
        jdbc.update("""
                insert into transactions (uid, created_at, modified_at, user_uid, wallet_uid,
                                          amount, type, status, fee, group_uid, target_wallet_uid)
                values (?, now(), now(), ?, ?, ?, 'TRANSFER_OUT', 'PENDING', ?, ?, ?)
                """, UUID.randomUUID(), owner, wallet, amount, fee, groupUid, targetWallet);
    }

    @Test
    @DisplayName("debit/credit маршрутизируются по владельцу: чужой userUid не меняет баланс")
    void debitAndCreditUseOwnerForRouting() throws Exception {
        UUID owner = userOnShard(0);
        UUID other = userOnShard(1);
        UUID wallet = createWalletViaApi(owner, usdTypeUid());
        jdbc0().update("update wallets set balance = 200 where uid = ?", wallet);

        assertThatThrownBy(() -> walletService.debit(wallet, other, new BigDecimal("10")))
                .isInstanceOf(NotFoundException.class);
        assertThat(jdbc0().queryForObject("select balance from wallets where uid = ?",
                BigDecimal.class, wallet)).isEqualByComparingTo("200");

        walletService.debit(wallet, owner, new BigDecimal("10"));
        assertThat(jdbc0().queryForObject("select balance from wallets where uid = ?",
                BigDecimal.class, wallet)).isEqualByComparingTo("190");

        walletService.credit(wallet, owner, new BigDecimal("5"));
        assertThat(jdbc0().queryForObject("select balance from wallets where uid = ?",
                BigDecimal.class, wallet)).isEqualByComparingTo("195");

        assertThatThrownBy(() -> walletService.credit(wallet, other, BigDecimal.ONE))
                .isInstanceOf(NotFoundException.class);
        assertThat(jdbc0().queryForObject("select balance from wallets where uid = ?",
                BigDecimal.class, wallet)).isEqualByComparingTo("195");
    }

    @Test
    @DisplayName("данные владельца на одном шарде; ноги перевода — по одной на каждом шарде")
    void userDataOnOneShardAndTransferLegsAcrossShards() throws Exception {
        UUID ownerA = userOnShard(0);
        UUID ownerB = userOnShard(1);
        UUID typeA = usdTypeUid();
        UUID typeB = usdTypeUid();
        UUID walletA = createWalletViaApi(ownerA, typeA);
        UUID walletB = createWalletViaApi(ownerB, typeB);

        // Депозит A: кошелёк, транзакция и outbox владельца — на его шарде.
        String depositBody = mockMvc.perform(post("/api/v1/transactions/deposit/confirm")
                        .header("X-User-Uid", ownerA.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "walletUid", walletA.toString(),
                                "amount", 10,
                                "idempotencyKey", "sharding-dep-00000001"))))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        UUID depositId = UUID.fromString(json.readTree(depositBody).get("transactionId").asString());

        assertThat(countOn(jdbc0(), "select count(*) from wallets where user_uid = ?", ownerA)).isEqualTo(1);
        assertThat(countOn(jdbc1(), "select count(*) from wallets where user_uid = ?", ownerA)).isZero();
        assertThat(countOn(jdbc0(), "select count(*) from transactions where uid = ?", depositId)).isEqualTo(1);
        assertThat(countOn(jdbc1(), "select count(*) from transactions where uid = ?", depositId)).isZero();
        assertThat(countOn(jdbc0(), "select count(*) from outbox_events where user_uid = ?", ownerA)).isEqualTo(1);
        assertThat(countOn(jdbc1(), "select count(*) from outbox_events where user_uid = ?", ownerA)).isZero();

        // Перевод A(шард 0) → B(шард 1): по одной ноге на каждом шарде.
        jdbc0().update("update wallets set balance = 500 where uid = ?", walletA);
        String transferBody = mockMvc.perform(post("/api/v1/transactions/transfer/confirm")
                        .header("X-User-Uid", ownerA.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "walletUid", walletA.toString(),
                                "targetWalletUid", walletB.toString(),
                                "amount", 100,
                                "idempotencyKey", "sharding-tr-000000001"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.type").value("TRANSFER"))
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andReturn().getResponse().getContentAsString();
        UUID groupUid = UUID.fromString(json.readTree(transferBody).get("transactionId").asString());

        assertThat(countOn(jdbc0(), """
                select count(*) from transactions
                where group_uid = ? and type = 'TRANSFER_OUT' and user_uid = ? and status = 'COMPLETED'
                """, groupUid, ownerA)).isEqualTo(1);
        assertThat(countOn(jdbc1(), """
                select count(*) from transactions
                where group_uid = ? and type = 'TRANSFER_OUT'
                """, groupUid)).isZero();
        assertThat(countOn(jdbc1(), """
                select count(*) from transactions
                where group_uid = ? and type = 'TRANSFER_IN' and user_uid = ? and status = 'COMPLETED'
                """, groupUid, ownerB)).isEqualTo(1);
        assertThat(countOn(jdbc0(), """
                select count(*) from transactions
                where group_uid = ? and type = 'TRANSFER_IN'
                """, groupUid)).isZero();
        assertThat(jdbc0().queryForObject("select balance from wallets where uid = ?",
                BigDecimal.class, walletA)).isEqualByComparingTo("399.50");
        assertThat(jdbc1().queryForObject("select balance from wallets where uid = ?",
                BigDecimal.class, walletB)).isEqualByComparingTo("100");
    }

    @Test
    @DisplayName("сбой после списания/зачисления: recovery дважды доводит перевод, обе ноги COMPLETED")
    void recoveryCompletesInterruptedTransferTwice() throws Exception {
        // Сбой после списания: у отправителя (шард 0) PENDING TRANSFER_OUT, баланс уже списан,
        // у получателя (шард 1) ещё нет ни зачисления, ни TRANSFER_IN.
        UUID sourceOwner = userOnShard(0);
        UUID targetOwner = userOnShard(1);
        UUID sourceWallet = createWalletViaApi(sourceOwner, usdTypeUid());
        UUID targetWallet = createWalletViaApi(targetOwner, usdTypeUid());
        jdbc0().update("update wallets set balance = 399 where uid = ?", sourceWallet);
        UUID groupAfterDebit = UUID.randomUUID();
        insertPendingOutLeg(jdbc0(), sourceOwner, sourceWallet, targetWallet, groupAfterDebit, 100, 1);

        transferRecoveryJob.recover();
        transferRecoveryJob.recover();

        assertThat(countOn(jdbc0(), """
                select count(*) from transactions
                where group_uid = ? and type = 'TRANSFER_OUT' and status = 'COMPLETED'
                """, groupAfterDebit)).isEqualTo(1);
        assertThat(countOn(jdbc1(), """
                select count(*) from transactions
                where group_uid = ? and type = 'TRANSFER_IN' and status = 'COMPLETED'
                """, groupAfterDebit)).isEqualTo(1);
        assertThat(jdbc0().queryForObject("select balance from wallets where uid = ?",
                BigDecimal.class, sourceWallet)).isEqualByComparingTo("399");
        assertThat(jdbc1().queryForObject("select balance from wallets where uid = ?",
                BigDecimal.class, targetWallet)).isEqualByComparingTo("100");

        // Сбой после зачисления: источник уже списан (399), получатель уже зачислен (100),
        // TRANSFER_OUT у отправителя ещё PENDING, есть пара TRANSFER_IN (PENDING).
        UUID sourceOwner2 = userOnShard(0);
        UUID targetOwner2 = userOnShard(1);
        UUID sourceWallet2 = createWalletViaApi(sourceOwner2, usdTypeUid());
        UUID targetWallet2 = createWalletViaApi(targetOwner2, usdTypeUid());
        jdbc0().update("update wallets set balance = 399 where uid = ?", sourceWallet2);
        jdbc1().update("update wallets set balance = 100 where uid = ?", targetWallet2);
        UUID groupAfterCredit = UUID.randomUUID();
        insertPendingOutLeg(jdbc0(), sourceOwner2, sourceWallet2, targetWallet2, groupAfterCredit, 100, 1);
        insertPendingLeg(jdbc1(), targetOwner2, targetWallet2, "TRANSFER_IN",
                groupAfterCredit.toString(), 100, 0);

        transferRecoveryJob.recover();
        transferRecoveryJob.recover();

        assertThat(countOn(jdbc0(), """
                select count(*) from transactions
                where group_uid = ? and type = 'TRANSFER_OUT' and status = 'COMPLETED'
                """, groupAfterCredit)).isEqualTo(1);
        assertThat(countOn(jdbc1(), """
                select count(*) from transactions
                where group_uid = ? and type = 'TRANSFER_IN' and status = 'COMPLETED'
                """, groupAfterCredit)).isEqualTo(1);
        assertThat(jdbc0().queryForObject("select balance from wallets where uid = ?",
                BigDecimal.class, sourceWallet2)).isEqualByComparingTo("399");
        // Зачисление однократное: повторный recovery не увеличивает баланс получателя.
        assertThat(jdbc1().queryForObject("select balance from wallets where uid = ?",
                BigDecimal.class, targetWallet2)).isEqualByComparingTo("100");
    }
}
