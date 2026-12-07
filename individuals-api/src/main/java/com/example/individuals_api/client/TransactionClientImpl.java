package com.example.individuals_api.client;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.util.MultiValueMap;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.util.UriBuilder;
import reactor.core.publisher.Mono;

/**
 * Адаптер порта {@link TransactionClient} поверх {@link WebClient}.
 *
 * <p>Запросы типизированы, ответы десериализуются в DTO transaction-service;
 * при ошибке тело не разбирается, но HTTP-статус сохраняется.</p>
 */
@Component
public class TransactionClientImpl implements TransactionClient {

    private final WebClient webClient;

    public TransactionClientImpl(
            @Value("${transaction-service.base-url:http://localhost:8082/api/v1}") String baseUrl) {
        this.webClient = WebClient.builder().baseUrl(baseUrl).build();
    }

    @Override
    public <T> Mono<ResponseEntity<T>> post(String path, Object body,
                                            ParameterizedTypeReference<T> responseType) {
        return webClient.post()
                .uri(path)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .exchangeToMono(response -> toEntity(response, responseType));
    }

    @Override
    public <T> Mono<ResponseEntity<T>> get(String path, MultiValueMap<String, String> query,
                                           ParameterizedTypeReference<T> responseType) {
        return webClient.get()
                .uri(uriBuilder -> {
                    UriBuilder builder = uriBuilder.path(path);
                    if (query != null) {
                        query.forEach((name, values) ->
                                values.forEach(value -> builder.queryParam(name, value)));
                    }
                    return builder.build();
                })
                .exchangeToMono(response -> toEntity(response, responseType));
    }

    private <T> Mono<ResponseEntity<T>> toEntity(ClientResponse response,
                                                 ParameterizedTypeReference<T> responseType) {
        if (response.statusCode().isError()) {
            // Ошибку не разбираем: клиенту важен статус, а тело — забота transaction-service.
            return response.releaseBody()
                    .then(Mono.just(ResponseEntity.status(response.statusCode()).build()));
        }
        return response.bodyToMono(responseType)
                .map(payload -> ResponseEntity.status(response.statusCode()).body(payload))
                .defaultIfEmpty(ResponseEntity.status(response.statusCode()).build());
    }
}
