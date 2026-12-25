-- Уникальность кошелька одного типа у пользователя.
-- Журнал дедупликации old_uid → keep_uid сохраняется: после миграции всех шардов
-- ShardingConfig.reconcileWalletReferences применяет его к transactions.target_wallet_uid
-- (и wallet_uid) на каждом шарде — ссылка из истории отправителя на другом шарде не
-- останется на удалённом дубле.
CREATE TABLE IF NOT EXISTS wallet_dedup_map (
    old_uid  UUID PRIMARY KEY,
    keep_uid UUID NOT NULL
);

INSERT INTO wallet_dedup_map (old_uid, keep_uid)
SELECT uid, keep_uid
FROM (
    SELECT uid,
           row_number() OVER (PARTITION BY user_uid, wallet_type_uid ORDER BY created_at, uid) AS rn,
           first_value(uid) OVER (PARTITION BY user_uid, wallet_type_uid ORDER BY created_at, uid) AS keep_uid
    FROM wallets
) ranked
WHERE rn > 1
ON CONFLICT (old_uid) DO NOTHING;

UPDATE wallets k
SET balance = k.balance + s.extra
FROM (
    SELECT m.keep_uid, SUM(w.balance) AS extra
    FROM wallet_dedup_map m
    JOIN wallets w ON w.uid = m.old_uid
    GROUP BY m.keep_uid
) s
WHERE k.uid = s.keep_uid;

UPDATE transactions t
SET wallet_uid = m.keep_uid
FROM wallet_dedup_map m
WHERE t.wallet_uid = m.old_uid;

UPDATE transactions t
SET target_wallet_uid = m.keep_uid
FROM wallet_dedup_map m
WHERE t.target_wallet_uid = m.old_uid;

DELETE FROM wallets w
USING wallet_dedup_map m
WHERE w.uid = m.old_uid;

CREATE UNIQUE INDEX IF NOT EXISTS uk_wallets_user_type
    ON wallets (user_uid, wallet_type_uid);
