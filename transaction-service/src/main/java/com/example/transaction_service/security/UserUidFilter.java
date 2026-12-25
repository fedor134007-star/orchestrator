package com.example.transaction_service.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;

/**
 * Извлекает владельца из заголовка X-User-Uid и кладёт его в {@link UserContext}.
 *
 * <p>Все операции с кошельками и транзакциями ищут записи по паре (userUid, uuid),
 * поэтому запрос без заголовка на /api/** отклоняется с 400.</p>
 */
@Component
public class UserUidFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-User-Uid";

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        if (!request.getRequestURI().startsWith("/api/")) {
            filterChain.doFilter(request, response);
            return;
        }

        String header = request.getHeader(HEADER);
        if (header == null || header.isBlank()) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST, "Missing header " + HEADER);
            return;
        }
        try {
            UserContext.set(UUID.fromString(header.trim()));
            filterChain.doFilter(request, response);
        } catch (IllegalArgumentException ex) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST, "Invalid " + HEADER + ": " + header);
        } finally {
            UserContext.clear();
        }
    }
}
