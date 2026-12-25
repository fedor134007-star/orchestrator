-- Единый broadcast-справочник типов кошельков: одинаковые UID и состав на всех шардах.
-- V001 раньше генерировал разные UUID на каждом шарде (два USD, без RUB), из-за чего
-- тип из GET /wallet-types мог не найтись при поиске по его UUID на другом шарде.

DROP INDEX IF EXISTS uk_wallets_user_type;

-- 1) Старые типы переводим на канонические UID по валюте.
UPDATE wallets w
SET wallet_type_uid = CASE wt.currency_code
        WHEN 'USD' THEN '10000000-0000-0000-0000-000000000001'::uuid
        WHEN 'EUR' THEN '10000000-0000-0000-0000-000000000002'::uuid
        WHEN 'RUB' THEN '10000000-0000-0000-0000-000000000003'::uuid
    END
FROM wallet_types wt
WHERE w.wallet_type_uid = wt.uid
  AND wt.currency_code IN ('USD', 'EUR', 'RUB');

-- 2) После слияния двух USD-типов у пользователя могли остаться два кошелька
-- одной валюты — дедуплицируем (как V006). old_uid → keep_uid пишем в wallet_dedup_map,
-- чтобы ShardingConfig после миграций всех шардов поправил межшардовые ссылки.
CREATE TEMP TABLE tmp_wallet_dups AS
WITH ranked AS (
    SELECT uid,
           row_number() OVER (PARTITION BY user_uid, wallet_type_uid ORDER BY created_at, uid) AS rn,
           first_value(uid) OVER (PARTITION BY user_uid, wallet_type_uid ORDER BY created_at, uid) AS keep_uid
    FROM wallets
)
SELECT uid, keep_uid FROM ranked WHERE rn > 1;

INSERT INTO wallet_dedup_map (old_uid, keep_uid)
SELECT uid, keep_uid FROM tmp_wallet_dups
ON CONFLICT (old_uid) DO NOTHING;

UPDATE wallets k
SET balance = k.balance + s.extra
FROM (
    SELECT d.keep_uid, SUM(w.balance) AS extra
    FROM tmp_wallet_dups d
    JOIN wallets w ON w.uid = d.uid
    GROUP BY d.keep_uid
) s
WHERE k.uid = s.keep_uid;

UPDATE transactions t
SET wallet_uid = d.keep_uid
FROM tmp_wallet_dups d
WHERE t.wallet_uid = d.uid;

UPDATE transactions t
SET target_wallet_uid = d.keep_uid
FROM tmp_wallet_dups d
WHERE t.target_wallet_uid = d.uid;

DELETE FROM wallets w
USING tmp_wallet_dups d
WHERE w.uid = d.uid;

DROP TABLE tmp_wallet_dups;

-- 3) Один активный тип на валюту: USD, EUR, RUB.
DELETE FROM wallet_types;

INSERT INTO wallet_types (uid, name, currency_code, status) VALUES
    ('10000000-0000-0000-0000-000000000001', 'STANDARD', 'USD', 'ACTIVE'),
    ('10000000-0000-0000-0000-000000000002', 'STANDARD', 'EUR', 'ACTIVE'),
    ('10000000-0000-0000-0000-000000000003', 'STANDARD', 'RUB', 'ACTIVE');

CREATE UNIQUE INDEX IF NOT EXISTS uk_wallets_user_type
    ON wallets (user_uid, wallet_type_uid);
