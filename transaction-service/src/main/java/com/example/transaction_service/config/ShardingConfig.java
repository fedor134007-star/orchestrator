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
import java.util.LinkedHashMap;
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
                  - !SHARDING
                    tables:
                      wallet_types:
                        actualDataNodes: ds_${0..1}.wallet_types
                        databaseStrategy:
                          standard:
                            shardingColumn: uid
                            shardingAlgorithmName: uid_mod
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
                      uid_mod:
                        type: INLINE
                        props:
                          algorithm-expression: ds_${Math.abs(uid.hashCode()) % 2}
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
        migrate(url0, username, password, locations);
        migrate(url1, username, password, locations);
        reconcileWalletReferences(url0, url1, username, password);
    }

    private static void migrate(String url, String username, String password, String locations) {
        Flyway.configure()
                .dataSource(url, username, password)
                .locations(locations)
                .load()
                .migrate();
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
                    rewriteReferences(connection, "target_wallet_uid", entry.getKey(), entry.getValue());
                    rewriteReferences(connection, "wallet_uid", entry.getKey(), entry.getValue());
                }
            } catch (SQLException ex) {
                throw new IllegalStateException("Не удалось поправить ссылки на кошельки шарда " + url, ex);
            }
        }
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
