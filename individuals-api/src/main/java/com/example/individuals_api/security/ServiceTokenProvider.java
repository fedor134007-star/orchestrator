package com.example.individuals_api.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Map;

/**
 * Сервисный токен (Keycloak, grant client_credentials) для вызовов
 * transaction-service. Кэшируется до истечения срока (минус запас 30 секунд).
 */
@Component
public class ServiceTokenProvider {

    private static final Logger log = LoggerFactory.getLogger(ServiceTokenProvider.class);

    private final WebClient keycloak;
    private final String clientId;
    private final String clientSecret;

    private volatile CachedToken cache = CachedToken.empty();

    public ServiceTokenProvider(
            @Value("${transaction-service.service-token.token-uri:http://keycloak:8080/realms/individual/protocol/openid-connect/token}")
            String tokenUri,
            @Value("${transaction-service.service-token.client-id:transaction-service-gateway}") String clientId,
            @Value("${transaction-service.service-token.client-secret:ts-gateway-secret}") String clientSecret) {
        this.clientId = clientId;
        this.clientSecret = clientSecret;
        this.keycloak = WebClient.builder().baseUrl(tokenUri).build();
    }

    public Mono<String> token() {
        CachedToken current = cache;
        if (current.isValid()) {
            return Mono.just(current.token());
        }
        return fetch()
                .doOnNext(fetched -> cache = fetched)
                .map(CachedToken::token);
    }

    private Mono<CachedToken> fetch() {
        String form = "grant_type=client_credentials&client_id=" + clientId
                + "&client_secret=" + clientSecret;
        return keycloak.post()
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .bodyValue(form)
                .retrieve()
                .bodyToMono(Map.class)
                .map(body -> {
                    String token = (String) body.get("access_token");
                    Object expiresIn = body.get("expires_in");
                    long seconds = expiresIn instanceof Number number ? number.longValue() : 300;
                    Instant expiresAt = Instant.now().plusSeconds(Math.max(seconds - 30, 5));
                    return new CachedToken(token, expiresAt);
                })
                .doOnError(error -> log.warn("Не удалось получить сервисный токен: {}", error.getMessage()));
    }

    private record CachedToken(String token, Instant expiresAt) {

        static CachedToken empty() {
            return new CachedToken(null, Instant.EPOCH);
        }

        boolean isValid() {
            return token != null && Instant.now().isBefore(expiresAt);
        }
    }
}
