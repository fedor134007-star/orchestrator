package com.example.individuals_api.client;

import com.example.individuals_api.security.ServiceTokenProvider;
import io.netty.channel.ChannelOption;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.util.MultiValueMap;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

/**
 * Адаптер порта {@link TransactionClient} поверх {@link WebClient}.
 *
 * <p>Каждый вызов подписывается сервисным JWT (Keycloak, role SERVICE) и передаёт
 * владельца в заголовке X-User-Uid. Соединение и ответ ограничены таймаутами,
 * чтобы недоступный transaction-service не подвешивал шлюз.</p>
 */
@Component
public class TransactionClientImpl implements TransactionClient {

    private final WebClient webClient;
    private final ServiceTokenProvider serviceToken;

    public TransactionClientImpl(
            @Value("${transaction-service.base-url:http://localhost:8082/api/v1}") String baseUrl,
            ServiceTokenProvider serviceToken) {
        this.serviceToken = serviceToken;
        HttpClient httpClient = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 2000)
                .responseTimeout(Duration.ofSeconds(10));
        this.webClient = WebClient.builder()
                .baseUrl(baseUrl)
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .build();
    }

    @Override
    public <T> Mono<ResponseEntity<T>> post(String path, Object body,
                                            ParameterizedTypeReference<T> responseType, UUID userUid) {
        return serviceToken.token().flatMap(token -> webClient.post()
                .uri(path)
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer " + token)
                .header("X-User-Uid", userUid.toString())
                .bodyValue(body)
                .exchangeToMono(response -> toEntity(response, responseType)));
    }

    @Override
    public <T> Mono<ResponseEntity<T>> get(String path, MultiValueMap<String, String> query,
                                           ParameterizedTypeReference<T> responseType, UUID userUid) {
        String queryString = path;
        if (query != null && !query.isEmpty()) {
            UriComponentsBuilder builder = UriComponentsBuilder.fromPath(path);
            query.forEach((name, values) -> values.forEach(value -> builder.queryParam(name, value)));
            queryString = builder.build().encode().toUriString();
        }
        final String uri = queryString;
        return serviceToken.token().flatMap(token -> webClient.get()
                .uri(uri)
                .header("Authorization", "Bearer " + token)
                .header("X-User-Uid", userUid.toString())
                .exchangeToMono(response -> toEntity(response, responseType)));
    }

    @SuppressWarnings("unchecked")
    private <T> Mono<ResponseEntity<T>> toEntity(ClientResponse response,
                                                 ParameterizedTypeReference<T> responseType) {
        if (response.statusCode().isError()) {
            // Тело ошибки (RFC 9457: status, code, detail, errors) пробрасываем как есть.
            return response.bodyToMono(String.class)
                    .map(body -> ResponseEntity.status(response.statusCode()).body((T) parseError(body)))
                    .defaultIfEmpty(ResponseEntity.status(response.statusCode()).build());
        }
        return response.bodyToMono(responseType)
                .map(payload -> ResponseEntity.status(response.statusCode()).body(payload))
                .defaultIfEmpty(ResponseEntity.status(response.statusCode()).build());
    }

    private Object parseError(String body) {
        try {
            return new tools.jackson.databind.ObjectMapper().readValue(body, Map.class);
        } catch (Exception malformed) {
            return body;
        }
    }
}
