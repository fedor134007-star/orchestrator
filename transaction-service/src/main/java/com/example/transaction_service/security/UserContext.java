package com.example.transaction_service.security;

import java.util.UUID;

/** Идентификатор пользователя, извлечённый из заголовка X-User-Uid на время запроса. */
public final class UserContext {

    private static final ThreadLocal<UUID> USER_UID = new ThreadLocal<>();

    private UserContext() {
    }

    public static void set(UUID userUid) {
        USER_UID.set(userUid);
    }

    /** @return userUid текущего запроса или {@code null}, если заголовок не передавался */
    public static UUID get() {
        return USER_UID.get();
    }

    public static void clear() {
        USER_UID.remove();
    }
}
