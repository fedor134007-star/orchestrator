package com.example.individuals_api.client;

import net.generated.individuals.dto.*;
import reactor.core.publisher.Mono;

import java.util.UUID;

import java.util.Map;

public interface KeycloakClient {

    Mono<String> register(RegistrationRequest registrationRequest, UUID userUid);

    Mono<CurrentUserResponse> getCurrentUser(String userId);


    Mono<TokenResponse> login(LoginRequest request);

    Mono<TokenResponse> refreshToken(RefreshTokenRequest refreshTokenRequest);
}
