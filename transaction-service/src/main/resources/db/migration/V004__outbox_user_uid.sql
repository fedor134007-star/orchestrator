-- outbox шардируется по владельцу: денормализуем user_uid из транзакций.
ALTER TABLE outbox_events ADD COLUMN IF NOT EXISTS user_uid UUID;

-- Заполняем по существующим событиям (aggregate_id — uid транзакции/кошелька).
UPDATE outbox_events AS o
SET user_uid = t.user_uid
FROM transactions t
WHERE o.aggregate_id = t.uid
  AND o.user_uid IS NULL;
