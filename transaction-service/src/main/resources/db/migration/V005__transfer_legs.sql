-- Перевод разбит на две ноги: TRANSFER_OUT (списание) и TRANSFER_IN (зачисление).
-- Обе ноги связаны group_uid; recovery-джоб находит сиротские ноги и компенсирует.
ALTER TABLE transactions ADD COLUMN IF NOT EXISTS group_uid UUID;

-- Разрешаем типы ног перевода.
ALTER TABLE transactions DROP CONSTRAINT IF EXISTS transactions_type_check;
ALTER TABLE transactions ADD CONSTRAINT transactions_type_check
    CHECK (type IN ('DEPOSIT', 'WITHDRAWAL', 'TRANSFER', 'TRANSFER_OUT', 'TRANSFER_IN'));
CREATE INDEX IF NOT EXISTS idx_transactions_group_uid
    ON transactions (group_uid) WHERE group_uid IS NOT NULL;
