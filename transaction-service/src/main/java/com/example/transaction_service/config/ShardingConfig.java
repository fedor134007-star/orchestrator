package com.example.transaction_service.config;

import org.apache.shardingsphere.driver.api.yaml.YamlShardingSphereDataSourceFactory;
import org.flywaydb.core.Flyway;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Шардирование через Apache ShardingSphere JDBC.
 *
 * <p>Данные разложены по двум базам: {@code wallets}, {@code transactions} и
 * {@code outbox_events} — по хешу user_uid, чтобы все данные владельца жили на
 * одном шарде (локальные запросы по владельцу, уникальный индекс идемпотентности).
 * {@code wallet_types} остаётся справочником. Запросы без ключа шардирования
 * (например, вычитка outbox) маршрутизируются на все шарды.</p>
 *
 * <p>Flyway накатывается отдельно на каждый шард обычным JDBC-подключением —
 * до создания ShardingSphere DataSource, иначе DDL пришлось бы протаскивать
 * через маршрутизатор.</p>
 */
@Configuration
@ConditionalOnProperty(name = "app.sharding.enabled", havingValue = "true", matchIfMissing = true)
public class ShardingConfig {

    /** Единый broadcast-справочник: один тип на валюту с одинаковым UID на всех шардах. */
    private static final Map<String, UUID> CANONICAL_WALLET_TYPES = Map.of(
            "USD", UUID.fromString("10000000-0000-0000-0000-000000000001"),
            "EUR", UUID.fromString("10000000-0000-0000-0000-000000000002"),
            "RUB", UUID.fromString("10000000-0000-0000-0000-000000000003"));

    @Bean
    DataSource dataSource(
            @Value("${app.shards.url0}") String url0,
            @Value("${app.shards.url1}") String url1,
            @Value("${app.shards.username:postgres}") String username,
            @Value("${app.shards.password:postgres}") String password,
            @Value("${spring.flyway.locations:classpath:db/migration}") String locations) {

        migrateShards(url0, url1, username, password, locations);

        String yaml = """
                dataSources:
                  ds_0:
                    dataSourceClassName: com.zaxxer.hikari.HikariDataSource
                    driverClassName: org.postgresql.Driver
                    jdbcUrl: __URL0__
                    username: __USER__
                    password: __PASSWORD__
                  ds_1:
                    dataSourceClassName: com.zaxxer.hikari.HikariDataSource
                    driverClassName: org.postgresql.Driver
                    jdbcUrl: __URL1__
                    username: __USER__
                    password: __PASSWORD__
                rules:
                  - !TRANSACTION
                    defaultType: XA
                    providerType: Atomikos
                  - !BROADCAST
                    tables:
                      - wallet_types
                  - !SHARDING
                    tables:
                      wallets:
                        actualDataNodes: ds_${0..1}.wallets
                        databaseStrategy:
                          standard:
                            shardingColumn: user_uid
                            shardingAlgorithmName: user_uid_mod
                      transactions:
                        actualDataNodes: ds_${0..1}.transactions
                        databaseStrategy:
                          standard:
                            shardingColumn: user_uid
                            shardingAlgorithmName: user_uid_mod
                      outbox_events:
                        actualDataNodes: ds_${0..1}.outbox_events
                        databaseStrategy:
                          standard:
                            shardingColumn: user_uid
                            shardingAlgorithmName: user_uid_mod
                    shardingAlgorithms:
                      user_uid_mod:
                        type: INLINE
                        props:
                          algorithm-expression: ds_${Math.abs(user_uid.hashCode()) % 2}
                """
                .replace("__URL0__", url0)
                .replace("__URL1__", url1)
                .replace("__USER__", username)
                .replace("__PASSWORD__", password);

        try {
            return YamlShardingSphereDataSourceFactory.createDataSource(
                    yaml.getBytes(StandardCharsets.UTF_8));
        } catch (SQLException | IOException ex) {
            throw new IllegalStateException("Не удалось создать ShardingSphere DataSource", ex);
        }
    }

    /**
     * Накатывает миграции на каждый шард, затем чинит межшардовые ссылки, затронутые
     * дедупликацией кошельков: V006 пишет пары old_uid → keep_uid в wallet_dedup_map
     * на своём шарде, а после миграции всех шардов эти пары применяются к ссылкам
     * transactions.target_wallet_uid / wallet_uid на КАЖДОМ шарде. Без этого
     * TRANSFER_OUT у отправителя на другом шарде остался бы с UUID удалённого дубля.
     */
    static void migrateShards(String url0, String url1, String username, String password, String locations) {
        // Фаза 1: до V006 (дедупликация кошельков внутри шарда).
        migrateTo(url0, username, password, locations, "006");
        migrateTo(url1, username, password, locations, "006");

        // Фаза 2: до V007 — приводим типы кошельков к каноническим UID по валюте,
        // используя ОБЪЕДИНЁННЫЙ справочник обоих шардов (до V007 он разный).
        normalizeWalletTypes(url0, url1, username, password);

        // Фаза 3: V007+ (единый справочник, дедупликация после слияния USD-типов)
        // и межшардовая починка ссылок из wallet_dedup_map.
        migrateTo(url0, username, password, locations, null);
        migrateTo(url1, username, password, locations, null);
        reconcileWalletReferences(url0, url1, username, password);
    }

    private static void migrateTo(String url, String username, String password, String locations, String target) {
        var config = Flyway.configure()
                .dataSource(url, username, password)
                .locations(locations);
        if (target != null) {
            config = config.target(target);
        }
        config.load().migrate();
    }

    /**
     * Старые типы кошельков генерировали разные UUID на каждом шарде, поэтому кошелёк
     * на одном шарде мог ссылаться на тип, существующий только на другом. Собираем
     * справочник uid → валюта с обоих шардов и переводим все кошельки на канонический UID.
     */
    private static void normalizeWalletTypes(String url0, String url1, String username, String password) {
        Map<UUID, String> currencyByType = new HashMap<>();
        for (String url : new String[]{url0, url1}) {
            try (Connection connection = DriverManager.getConnection(url, username, password);
                 PreparedStatement statement = connection.prepareStatement(
                         "select uid, currency_code from wallet_types");
                 ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    currencyByType.put(resultSet.getObject(1, UUID.class), resultSet.getString(2));
                }
            } catch (SQLException ex) {
                throw new IllegalStateException("Не удалось прочитать wallet_types шарда " + url, ex);
            }
        }
        for (String url : new String[]{url0, url1}) {
            try (Connection connection = DriverManager.getConnection(url, username, password);
                 PreparedStatement select = connection.prepareStatement(
                         "select uid, wallet_type_uid from wallets");
                 ResultSet resultSet = select.executeQuery()) {
                List<UUID[]> remap = new ArrayList<>();
                while (resultSet.next()) {
                    UUID walletUid = resultSet.getObject(1, UUID.class);
                    UUID typeUid = resultSet.getObject(2, UUID.class);
                    String currency = currencyByType.get(typeUid);
                    UUID canonical = currency == null ? null : CANONICAL_WALLET_TYPES.get(currency);
                    if (canonical != null && !canonical.equals(typeUid)) {
                        remap.add(new UUID[]{walletUid, canonical});
                    }
                }
                if (remap.isEmpty()) {
                    continue;
                }
                // Уникальный индекс V006 мог бы конфликтнуть при слиянии двух USD-типов;
                // V007 после дедупликации создаст его заново.
                try (var statement = connection.createStatement()) {
                    statement.execute("drop index if exists uk_wallets_user_type");
                }
                try (PreparedStatement update = connection.prepareStatement(
                        "update wallets set wallet_type_uid = ? where uid = ?")) {
                    for (UUID[] pair : remap) {
                        update.setObject(1, pair[1]);
                        update.setObject(2, pair[0]);
                        update.executeUpdate();
                    }
                }
            } catch (SQLException ex) {
                throw new IllegalStateException("Не удалось нормализовать wallet_types шарда " + url, ex);
            }
        }
    }

    private static void reconcileWalletReferences(String url0, String url1, String username, String password) {
        Map<UUID, UUID> mapping = new LinkedHashMap<>();
        for (String url : new String[]{url0, url1}) {
            try (Connection connection = DriverManager.getConnection(url, username, password);
                 PreparedStatement statement = connection.prepareStatement(
                         "select old_uid, keep_uid from wallet_dedup_map");
                 ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    mapping.put(resultSet.getObject(1, UUID.class), resultSet.getObject(2, UUID.class));
                }
            } catch (SQLException ex) {
                throw new IllegalStateException("Не удалось прочитать wallet_dedup_map шарда " + url, ex);
            }
        }
        if (mapping.isEmpty()) {
            return;
        }
        for (String url : new String[]{url0, url1}) {
            try (Connection connection = DriverManager.getConnection(url, username, password)) {
                for (Map.Entry<UUID, UUID> entry : mapping.entrySet()) {
                    UUID keep = resolveKeep(mapping, entry.getKey());
                    rewriteReferences(connection, "target_wallet_uid", entry.getKey(), keep);
                    rewriteReferences(connection, "wallet_uid", entry.getKey(), keep);
                }
            } catch (SQLException ex) {
                throw new IllegalStateException("Не удалось поправить ссылки на кошельки шарда " + url, ex);
            }
        }
    }

    /** Разворачивает цепочки old → keep → keep2 (после нескольких дедупликаций). */
    private static UUID resolveKeep(Map<UUID, UUID> mapping, UUID oldUid) {
        UUID current = oldUid;
        java.util.Set<UUID> seen = new java.util.HashSet<>();
        while (mapping.containsKey(current) && seen.add(current)) {
            current = mapping.get(current);
        }
        return current;
    }

    private static void rewriteReferences(Connection connection, String column, UUID oldUid, UUID keepUid)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "update transactions set " + column + " = ? where " + column + " = ?")) {
            statement.setObject(1, keepUid);
            statement.setObject(2, oldUid);
            statement.executeUpdate();
        }
    }
}
