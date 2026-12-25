package com.example.individuals_api.dto;

import net.generated.individuals.dto.RegistrationRequest;

import java.util.List;
import java.util.Map;
import java.util.UUID;

public record KeycloakUserRequest(
        String email,
        String firstName,
        String lastName,
        boolean enabled,
        boolean emailVerified,
        String username,
        Map<String, List<String>> attributes
) {
    public static KeycloakUserRequest from(RegistrationRequest request, UUID userUid) {
        return new KeycloakUserRequest(
                request.getEmail(),
                request.getFirstName(),
                request.getLastName(),
                true,
                true,
                request.getEmail(),
                Map.of("user_uid", List.of(userUid.toString()))
        );
    }
}