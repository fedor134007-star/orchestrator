package com.example.transaction_service;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Для бизнес-тестов: security-цепочка открыта (app.security.enabled=false выключает
 * сервисный JWT), но фильтр X-User-Uid продолжает работать — проверка владельца
 * тестируется без токенов.
 */
@TestConfiguration
public class OpenSecurityTestConfig {

    @Bean
    SecurityFilterChain openChain(HttpSecurity http) throws Exception {
        http.csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll());
        return http.build();
    }
}
