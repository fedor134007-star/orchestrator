package com.example.transaction_service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.postgresql.PostgreSQLContainer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Сервисный JWT на /api/** transaction-service:
 * без токена — 401, с пользовательским токеном — 403, с ролью SERVICE — пропуск.
 */
@SpringBootTest(properties = {
        "app.sharding.enabled=false",
        "spring.flyway.enabled=true",
        "app.outbox.publish-delay-ms=3600000",
        "logging.level.root=WARN"
})
@AutoConfigureMockMvc
@EmbeddedKafka(partitions = 1, topics = {
        "deposit.requested", "deposit.completed", "withdrawal.requested", "withdrawal.completed", "withdrawal.failed"
})
@TestPropertySource(properties = "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}")
@DisplayName("transaction-service: сервисный JWT на /api/**")
class SecurityIntegrationTest {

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

    /** Декодер без проверки подписи: в тесте подписи нет, проверяем только роли. */
    @TestConfiguration
    static class MockJwtDecoderConfig {

        @Bean
        JwtDecoder jwtDecoder() {
            return token -> {
                try {
                    String payload = token.split("\\.")[1];
                    payload += "=".repeat((4 - payload.length() % 4) % 4);
                    Map<String, Object> claims = new tools.jackson.databind.ObjectMapper()
                            .readValue(Base64.getUrlDecoder().decode(payload), Map.class);
                    Jwt.Builder builder = Jwt.withTokenValue(token).header("alg", "none");
                    claims.forEach((key, value) -> {
                        Object claimValue = value;
                        if (("exp".equals(key) || "iat".equals(key) || "nbf".equals(key))
                                && value instanceof Number number) {
                            claimValue = Instant.ofEpochSecond(number.longValue());
                        }
                        builder.claim(key, claimValue);
                    });
                    return builder.build();
                } catch (Exception ex) {
                    throw new IllegalArgumentException("Не удалось разобрать тестовый токен: " + ex, ex);
                }
            };
        }
    }

    @Test
    @DisplayName("без токена → 401")
    void noTokenIs401() throws Exception {
        mockMvc.perform(get("/api/v1/wallets/{uid}", UUID.randomUUID()))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("пользовательский токен без роли SERVICE → 403")
    void userTokenIs403() throws Exception {
        mockMvc.perform(get("/api/v1/wallets/{uid}", UUID.randomUUID())
                        .header("Authorization", "Bearer " + token("USER")))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("сервисный токен + X-User-Uid → 200")
    void serviceTokenPasses() throws Exception {
        UUID typeUid = jdbc.queryForObject(
                "select uid from wallet_types where currency_code = 'USD' limit 1", UUID.class);
        UUID userUid = UUID.randomUUID();
        UUID walletUid = UUID.randomUUID();
        jdbc.update("""
                        insert into wallets (uid, name, wallet_type_uid, user_uid, status, balance)
                        values (?, ?, ?, ?, 'ACTIVE', 0)
                        """,
                walletUid, "W", typeUid, userUid);

        mockMvc.perform(get("/api/v1/wallets/{uid}", walletUid)
                        .header("Authorization", "Bearer " + token("SERVICE"))
                        .header("X-User-Uid", userUid.toString()))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("сервисный токен без X-User-Uid → 400")
    void serviceTokenWithoutUserUidIs400() throws Exception {
        mockMvc.perform(get("/api/v1/wallets/{uid}", UUID.randomUUID())
                        .header("Authorization", "Bearer " + token("SERVICE")))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("actuator открыт без токена")
    void actuatorIsOpen() throws Exception {
        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk());
    }

    private static String token(String... roles) throws Exception {
        String header = base64url("{\"alg\":\"none\"}");
        Map<String, Object> claims = Map.of(
                "sub", "svc",
                "realm_access", Map.of("roles", Arrays.asList(roles)),
                "exp", Instant.now().plusSeconds(300).getEpochSecond());
        String payload = base64url(new tools.jackson.databind.ObjectMapper().writeValueAsString(claims));
        return header + "." + payload + ".";
    }

    private static String base64url(String raw) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }
}
