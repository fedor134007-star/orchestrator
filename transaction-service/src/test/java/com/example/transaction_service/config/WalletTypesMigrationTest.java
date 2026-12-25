package com.example.transaction_service.config;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** V007: старые разные справочники типов на шардах → единый broadcast-справочник USD/EUR/RUB. */
@DisplayName("V007: единый broadcast-справочник типов кошельков")
class WalletTypesMigrationTest {

    static final PostgreSQLContainer SHARD0 = new PostgreSQLContainer("postgres:17");
    static final PostgreSQLContainer SHARD1 = new PostgreSQLContainer("postgres:17");

    static {
        SHARD0.start();
        SHARD1.start();
    }

    private static final UUID CANONICAL_USD = UUID.fromString("10000000-0000-0000-0000-000000000001");
    private static final UUID CANONICAL_EUR = UUID.fromString("10000000-0000-0000-0000-000000000002");

    @Test
    @DisplayName("старые типы с разных шардов и дубли USD нормализуются, кошельки не висят")
    void normalizesLegacyWalletTypesAcrossShards() {
        migrateTo("005", SHARD0);
        migrateTo("005", SHARD1);
        JdbcTemplate j0 = jdbc(SHARD0);
        JdbcTemplate j1 = jdbc(SHARD1);

        // Удаляем новый канонический seed и воспроизводим старые разные справочники V001.
        j0.update("delete from wallet_types");
        j1.update("delete from wallet_types");
        UUID u0 = UUID.randomUUID();
        UUID e0 = UUID.randomUUID();
        UUID u1a = UUID.randomUUID();
        UUID u1b = UUID.randomUUID();
        UUID e1 = UUID.randomUUID();
        insertType(j0, u0, "STANDARD", "USD");
        insertType(j0, e0, "STANDARD", "EUR");
        insertType(j1, u1a, "STANDARD", "USD");
        insertType(j1, u1b, "SAVINGS", "USD");
        insertType(j1, e1, "STANDARD", "EUR");

        // Кошелёк на шарде 1 ссылается на тип USD, существующий только на шарде 0.
        UUID crossOwner = UUID.randomUUID();
        UUID crossWallet = UUID.randomUUID();
        insertWallet(j1, crossWallet, crossOwner, u0, "5", "now() - interval '3 days'");
        // Два разных USD-типа у одного пользователя после слияния станут дублем.
        UUID dupOwner = UUID.randomUUID();
        UUID keepWallet = UUID.randomUUID();
        UUID duplicateWallet = UUID.randomUUID();
        insertWallet(j1, keepWallet, dupOwner, u1a, "10", "now() - interval '2 days'");
        insertWallet(j1, duplicateWallet, dupOwner, u1b, "30", "now()");
        // EUR-кошелёк на шарде 0.
        UUID eurOwner = UUID.randomUUID();
        UUID eurWallet = UUID.randomUUID();
        insertWallet(j0, eurWallet, eurOwner, e0, "7", "now() - interval '1 day'");

        ShardingConfig.migrateShards(SHARD0.getJdbcUrl(), SHARD1.getJdbcUrl(),
                SHARD0.getUsername(), SHARD0.getPassword(), "classpath:db/migration");

        // На обоих шардах ровно один справочник: USD, EUR, RUB с одинаковыми UID.
        for (JdbcTemplate shard : List.of(j0, j1)) {
            assertThat(shard.queryForObject("select count(*) from wallet_types", Long.class)).isEqualTo(3);
            assertThat(shard.queryForList("select currency_code from wallet_types order by currency_code", String.class))
                    .containsExactly("EUR", "RUB", "USD");
            assertThat(shard.queryForObject(
                    "select uid from wallet_types where currency_code = 'USD'", UUID.class)).isEqualTo(CANONICAL_USD);
            assertThat(shard.queryForObject(
                    "select uid from wallet_types where currency_code = 'EUR'", UUID.class)).isEqualTo(CANONICAL_EUR);
            assertThat(shard.queryForObject(
                    "select count(*) from wallets w where not exists "
                            + "(select 1 from wallet_types t where t.uid = w.wallet_type_uid)",
                    Long.class)).isZero();
            assertThat(shard.queryForObject(
                    "select count(*) from pg_indexes where indexname = 'uk_wallets_user_type'", Long.class))
                    .isEqualTo(1);
        }

        // Межшардовая ссылка на тип (u0 с шарда 0) нормализована на канонический USD.
        assertThat(j1.queryForObject("select wallet_type_uid from wallets where uid = ?",
                UUID.class, crossWallet)).isEqualTo(CANONICAL_USD);
        assertThat(j1.queryForObject("select wallet_type_uid from wallets where uid = ?",
                UUID.class, keepWallet)).isEqualTo(CANONICAL_USD);
        assertThat(j0.queryForObject("select wallet_type_uid from wallets where uid = ?",
                UUID.class, eurWallet)).isEqualTo(CANONICAL_EUR);

        // Два USD-кошелька одного пользователя слиты в один: балансы сложены.
        assertThat(j1.queryForObject("select count(*) from wallets where user_uid = ?",
                Long.class, dupOwner)).isEqualTo(1);
        assertThat(j1.queryForObject("select uid from wallets where user_uid = ?",
                UUID.class, dupOwner)).isEqualTo(keepWallet);
        assertThat(j1.queryForObject("select balance from wallets where uid = ?",
                BigDecimal.class, keepWallet)).isEqualByComparingTo("40");
    }

    private static void migrateTo(String target, PostgreSQLContainer container) {
        Flyway.configure()
                .dataSource(container.getJdbcUrl(), container.getUsername(), container.getPassword())
                .locations("classpath:db/migration")
                .target(target)
                .load()
                .migrate();
    }

    private static void insertType(JdbcTemplate jdbc, UUID uid, String name, String currency) {
        jdbc.update("insert into wallet_types (uid, name, currency_code, status) values (?, ?, ?, 'ACTIVE')",
                uid, name, currency);
    }

    private static void insertWallet(JdbcTemplate jdbc, UUID uid, UUID owner, UUID type,
                                     String balance, String createdAt) {
        jdbc.update("insert into wallets (uid, created_at, modified_at, name, wallet_type_uid, user_uid, "
                        + "status, balance) values (?, " + createdAt + ", now(), 'STANDARD', ?, ?, 'ACTIVE', ?)",
                uid, type, owner, new BigDecimal(balance));
    }

    private static JdbcTemplate jdbc(PostgreSQLContainer container) {
        return new JdbcTemplate(new DriverManagerDataSource(
                container.getJdbcUrl(), container.getUsername(), container.getPassword()));
    }
}
