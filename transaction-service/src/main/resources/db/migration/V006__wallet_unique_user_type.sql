-- Уникальность кошелька одного типа у пользователя.
-- Сначала дедупликация существующих данных: оставляем самый ранний кошелёк пары
-- (user_uid, wallet_type_uid), переносим на него остатки и ссылки транзакций.
CREATE TEMP TABLE tmp_wallet_dups AS
WITH ranked AS (
    SELECT uid,
           row_number() OVER (PARTITION BY user_uid, wallet_type_uid ORDER BY created_at, uid) AS rn,
           first_value(uid) OVER (PARTITION BY user_uid, wallet_type_uid ORDER BY created_at, uid) AS keep_uid
    FROM wallets
)
SELECT uid, keep_uid FROM ranked WHERE rn > 1;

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

CREATE UNIQUE INDEX IF NOT EXISTS uk_wallets_user_type
    ON wallets (user_uid, wallet_type_uid);
