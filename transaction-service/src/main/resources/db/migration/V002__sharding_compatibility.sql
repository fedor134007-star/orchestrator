-- Межшардовые внешние ключи не поддерживаются: таблицы лежат в разных базах,
-- поэтому ссылочная целостность между ними проверяется приложением.
-- wallet_types и wallets/transactions могут оказаться на разных шардах.
ALTER TABLE wallets DROP CONSTRAINT IF EXISTS wallets_wallet_type_uid_fkey;
ALTER TABLE transactions DROP CONSTRAINT IF EXISTS transactions_wallet_uid_fkey;
