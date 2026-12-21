package com.example.transaction_service.config;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Миграция дедупликации кошельков на двух шардах: ссылка TRANSFER_OUT у отправителя
 * на первом шарде должна сохраниться и указывать на оставшийся кошелёк получателя
 * со второго шарда.
 */
@DisplayName("V006: дедупликация кошельков и межшардовые ссылки")
class WalletDedupMigrationTest {

    static final PostgreSQLContainer SHARD0 = new PostgreSQLContainer("postgres:17");
    static final PostgreSQLContainer SHARD1 = new PostgreSQLContainer("postgres:17");

    static {
        SHARD0.start();
        SHARD1.start();
    }

    @Test
    @DisplayName("дубль на втором шарде: ссылка отправителя с первого шарда переписана на оставшийся кошелёк")
    void dedupAcrossShardsKeepsSenderReferenceValid() {
        migrateTo("005", SHARD0);
        migrateTo("005", SHARD1);
        JdbcTemplate j0 = jdbc(SHARD0);
        JdbcTemplate j1 = jdbc(SHARD1);

        UUID walletType = UUID.randomUUID();
        UUID targetUser = UUID.randomUUID();
        UUID keepWallet = UUID.randomUUID();
        UUID dupWallet = UUID.randomUUID();
        j1.update("""
                insert into wallets (uid, created_at, modified_at, name, wallet_type_uid, user_uid, status, balance)
                values (?, now() - interval '2 days', now(), 'STANDARD', ?, ?, 'ACTIVE', 10)
                """, keepWallet, walletType, targetUser);
        j1.update("""
                insert into wallets (uid, created_at, modified_at, name, wallet_type_uid, user_uid, status, balance)
                values (?, now(), now(), 'STANDARD', ?, ?, 'ACTIVE', 30)
                """, dupWallet, walletType, targetUser);

        // Локальная транзакция получателя ссылается на удаляемый дубль.
        UUID localTx = UUID.randomUUID();
        j1.update("""
                insert into transactions (uid, created_at, modified_at, user_uid, wallet_uid,
                                          amount, type, status, fee)
                values (?, now(), now(), ?, ?, 30, 'DEPOSIT', 'COMPLETED', 0)
                """, localTx, targetUser, dupWallet);

        // TRANSFER_OUT отправителя на первом шарде ссылается на более поздний кошелёк получателя.
        UUID sender = UUID.randomUUID();
        UUID senderWallet = UUID.randomUUID();
        UUID senderTransfer = UUID.randomUUID();
        j0.update("""
                insert into transactions (uid, created_at, modified_at, user_uid, wallet_uid,
                                          amount, type, status, fee, target_wallet_uid, group_uid)
                values (?, now(), now(), ?, ?, 100, 'TRANSFER_OUT', 'PENDING', 1, ?, ?)
                """, senderTransfer, sender, senderWallet, dupWallet, senderTransfer);

        ShardingConfig.migrateShards(SHARD0.getJdbcUrl(), SHARD1.getJdbcUrl(),
                SHARD0.getUsername(), SHARD0.getPassword(), "classpath:db/migration");

        // На втором шарде остался один кошелёк, остатки merged.
        assertThat(j1.queryForObject("select count(*) from wallets where user_uid = ?",
                Long.class, targetUser)).isEqualTo(1);
        assertThat(j1.queryForObject("select uid from wallets where user_uid = ?",
                UUID.class, targetUser)).isEqualTo(keepWallet);
        assertThat(j1.queryForObject("select balance from wallets where uid = ?",
                BigDecimal.class, keepWallet)).isEqualByComparingTo("40");

        // Ссылка в истории отправителя на первом шарде указывает на существующий кошелёк.
        assertThat(j0.queryForObject("select target_wallet_uid from transactions where uid = ?",
                UUID.class, senderTransfer)).isEqualTo(keepWallet);
        assertThat(j0.queryForObject("select count(*) from wallets where uid = ?",
                Long.class, keepWallet)).isZero(); // кошелёк живёт на втором шарде
        assertThat(j1.queryForObject("select wallet_uid from transactions where uid = ?",
                UUID.class, localTx)).isEqualTo(keepWallet);

        // Уникальный индекс создан на обоих шардах.
        assertThat(j0.queryForObject("select count(*) from pg_indexes where indexname = 'uk_wallets_user_type'",
                Long.class)).isEqualTo(1);
        assertThat(j1.queryForObject("select count(*) from pg_indexes where indexname = 'uk_wallets_user_type'",
                Long.class)).isEqualTo(1);

        // Повторный запуск миграции не ломает данные и оставляет ссылку корректной.
        ShardingConfig.migrateShards(SHARD0.getJdbcUrl(), SHARD1.getJdbcUrl(),
                SHARD0.getUsername(), SHARD0.getPassword(), "classpath:db/migration");
        assertThat(j0.queryForObject("select target_wallet_uid from transactions where uid = ?",
                UUID.class, senderTransfer)).isEqualTo(keepWallet);
        assertThat(j1.queryForObject("select count(*) from wallets where user_uid = ?",
                Long.class, targetUser)).isEqualTo(1);
    }

    private static void migrateTo(String target, PostgreSQLContainer container) {
        Flyway.configure()
                .dataSource(container.getJdbcUrl(), container.getUsername(), container.getPassword())
                .locations("classpath:db/migration")
                .target(target)
                .load()
                .migrate();
    }

    private static JdbcTemplate jdbc(PostgreSQLContainer container) {
        return new JdbcTemplate(new DriverManagerDataSource(
                container.getJdbcUrl(), container.getUsername(), container.getPassword()));
    }
}
