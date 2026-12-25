-- Схема transaction-service.
--
-- wallets / transactions — предметная модель, wallet_types — справочник типов кошельков.
-- outbox_events — исходящие Kafka-события: пишутся в одной транзакции с доменными
-- изменениями, публикуются отдельным OutboxPublisher'ом с ретраями.
-- transactions.idempotency_key + уникальный индекс — защита от повторного confirm.

CREATE EXTENSION IF NOT EXISTS "uuid-ossp";

CREATE TABLE wallet_types (
    uid           UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    created_at    TIMESTAMP NOT NULL DEFAULT now(),
    modified_at   TIMESTAMP,
    name          VARCHAR(32) NOT NULL,
    currency_code VARCHAR(3) NOT NULL,
    status        VARCHAR(18) NOT NULL,
    archived_at   TIMESTAMP,
    user_type     VARCHAR(15),
    creator       VARCHAR(255),
    modifier      VARCHAR(255)
);

CREATE TABLE wallets (
    uid             UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    created_at      TIMESTAMP NOT NULL DEFAULT now(),
    modified_at     TIMESTAMP,
    name            VARCHAR(32) NOT NULL,
    wallet_type_uid UUID NOT NULL REFERENCES wallet_types (uid),
    user_uid        UUID NOT NULL,
    status          VARCHAR(30) NOT NULL,
    balance         DECIMAL NOT NULL DEFAULT 0.0,
    archived_at     TIMESTAMP
);

CREATE INDEX idx_wallets_user ON wallets (user_uid);

CREATE TABLE transactions (
    uid               UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    created_at        TIMESTAMP NOT NULL DEFAULT now(),
    modified_at       TIMESTAMP,
    user_uid          UUID NOT NULL,
    wallet_uid        UUID NOT NULL REFERENCES wallets (uid),
    amount            DECIMAL NOT NULL DEFAULT 0.0,
    type              VARCHAR(32) NOT NULL CHECK (type IN ('DEPOSIT', 'WITHDRAWAL', 'TRANSFER')),
    status            VARCHAR(32) NOT NULL,
    comment           VARCHAR(256),
    fee               DECIMAL,
    target_wallet_uid UUID,
    payment_method_id BIGINT,
    failure_reason    VARCHAR(256),
    idempotency_key   VARCHAR(64)
);

CREATE INDEX idx_transactions_wallet ON transactions (wallet_uid);
CREATE INDEX idx_transactions_user ON transactions (user_uid);

-- Повтор confirm с тем же ключом не создаёт вторую операцию.
CREATE UNIQUE INDEX uk_transactions_idempotency
    ON transactions (user_uid, type, idempotency_key)
    WHERE idempotency_key IS NOT NULL;

CREATE TABLE outbox_events (
    id            UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    aggregate_id  UUID NOT NULL,
    topic         VARCHAR(128) NOT NULL,
    payload       TEXT NOT NULL,
    trace_context VARCHAR(256),
    created_at    TIMESTAMP NOT NULL DEFAULT now(),
    sent_at       TIMESTAMP,
    attempts      INT NOT NULL DEFAULT 0
);

CREATE INDEX idx_outbox_unsent ON outbox_events (created_at)
    WHERE sent_at IS NULL;

-- Broadcast-справочник: одинаковые UID и один тип на валюту на всех шардах.
INSERT INTO wallet_types (uid, name, currency_code, status)
VALUES ('10000000-0000-0000-0000-000000000001', 'STANDARD', 'USD', 'ACTIVE'),
       ('10000000-0000-0000-0000-000000000002', 'STANDARD', 'EUR', 'ACTIVE'),
       ('10000000-0000-0000-0000-000000000003', 'STANDARD', 'RUB', 'ACTIVE');
