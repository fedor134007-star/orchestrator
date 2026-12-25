package com.example.individuals_api.client;

import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import reactor.core.publisher.Mono;

import java.util.UUID;

/**
 * Порт доступа к transaction-service.
 *
 * <p>Оркестратор — единственная точка входа для клиента: он валидирует пользователя
 * и пересылает типизированные запросы в transaction-service.</p>
 */
public interface TransactionClient {

    <T> Mono<ResponseEntity<T>> post(String path, Object body, ParameterizedTypeReference<T> responseType,
                                      UUID userUid);

    <T> Mono<ResponseEntity<T>> get(String path, MultiValueMap<String, String> query,
                                    ParameterizedTypeReference<T> responseType, UUID userUid);
}
