-- Полная идемпотентность: хэш тела запроса + уникальность по (user_uid, idempotency_key).
-- Хэш нужен, чтобы отличать повтор (то же тело) от переиспользования ключа (другое тело → 409).
ALTER TABLE transactions ADD COLUMN IF NOT EXISTS request_hash VARCHAR(64);

-- Старый индекс включал type; теперь ключ уникален в рамках пользователя целиком.
DROP INDEX IF EXISTS uk_transactions_idempotency;
CREATE UNIQUE INDEX uk_transactions_idempotency
    ON transactions (user_uid, idempotency_key)
    WHERE idempotency_key IS NOT NULL;
