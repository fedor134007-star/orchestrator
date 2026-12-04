# transaction-service

Микросервис **кошельков и транзакций** платёжной платформы (модуль 3).

## Что делает

| Сценарий | Поведение |
|---|---|
| `deposit` | `init` считает условия; `confirm` создаёт `PENDING` + outbox; внешний провайдер присылает `DepositCompleted`; консьюмер зачисляет и переводит в `COMPLETED` |
| `withdrawal` | `confirm` условно списывает `amount + fee`, создаёт `PENDING` + outbox; результат (`Completed`/`Failed`) обрабатывает консьюмер, при `Failed` деньги возвращаются |
| `transfer` | Полностью синхронный: debit + credit + `COMPLETED` в одной транзакции |

**Принципы:** `init` не пишет в БД; изменения состояния — только на `confirm`; исходящие события пишутся в `outbox_events` в одной транзакции с доменными изменениями; `confirm` идемпотентен по `Idempotency-Key`; Kafka-сообщения обрабатываются идемпотентно (`SELECT … FOR UPDATE`, переход только из `PENDING`, ack после commit).

## Технологии

Java 25, Spring Boot 4.0.7 (Spring MVC + Spring Data JPA), PostgreSQL 17, Apache Kafka, **Apache ShardingSphere JDBC** (2 шарда), Flyway, OpenAPI Generator (DTO + server interfaces), Testcontainers, JUnit 5, Micrometer/Prometheus, Logback JSON.

## Запуск

Из корня репозитория:

```bash
make all            # Nexus → публикация клиента → сборка образов → up
# или, если образы уже собраны:
docker compose up -d
```

Сервис слушает **8082** внутри контейнера, наружу проброшен как **8083** (порт 8082 занят persons-service).

Проверка:

```bash
curl localhost:8083/actuator/health
curl localhost:8083/actuator/prometheus | head
```

## Демо

```bash
TYPE=$(docker exec transaction-service-postgres psql -U postgres -d shard0 -tAc \
  "select uid from wallet_types where currency_code='USD' limit 1" | tr -d ' ')

WALLET=$(curl -s -X POST localhost:8083/api/v1/wallets \
  -H 'Content-Type: application/json' \
  -d "{\"walletTypeUid\":\"$TYPE\",\"userUid\":\"$(uuidgen | tr 'A-Z' 'a-z')\"}" \
  | python3 -c "import sys,json;print(json.load(sys.stdin)['uid'])")

# init — только расчёт
curl -s -X POST localhost:8083/api/v1/transactions/deposit/init \
  -H 'Content-Type: application/json' \
  -d "{\"walletUid\":\"$WALLET\",\"amount\":100}"

# confirm — PENDING + outbox
TX=$(curl -s -X POST localhost:8083/api/v1/transactions/deposit/confirm \
  -H 'Content-Type: application/json' \
  -d "{\"walletUid\":\"$WALLET\",\"amount\":100,\"idempotencyKey\":\"demo-1\"}" \
  | python3 -c "import sys,json;print(json.load(sys.stdin)['transactionId'])")

# эмулятор провайдера обрабатывает платёж за 3 секунды
sleep 4

curl -s localhost:8083/api/v1/transactions/$TX/status
curl -s localhost:8083/api/v1/wallets/$WALLET
```

Ожидаемо: `PENDING` сразу после confirm и `COMPLETED` с зачисленным балансом через ~3 секунды.

## Тесты

```bash
cd transaction-service && ./gradlew test
```

Интеграционные тесты: Testcontainers PostgreSQL + встроенный Kafka + MockMvc — 12 сценариев (кошельки, init без записи, deposit через Kafka, возврат при `Failed`, transfer, идемпотентность, статусы, поиск).

## Шардирование

`ShardingConfig` поднимает ShardingSphere поверх двух баз (`shard0`, `shard1`):

| Таблица | Ключ маршрутизации |
|---|---|
| `wallet_types` | `uid` |
| `wallets` | `uid` |
| `transactions` | `uid` |
| `outbox_events` | `id` |

Flyway накатывается на каждый шард отдельно. Межшардовые FK сняты (`V002`): ссылочная целостность между таблицами разных баз проверяется приложением.

## Диаграммы

- общие: [`../docs/sequences/08-10`](../docs/sequences/) — deposit / withdrawal / transfer;
- сервисные: [`docs/`](docs/) — C4, компоненты, блок-схема, модель данных, статусы.

## Известные ограничения

- перевод между шардами выполняется в LOCAL-транзакции ShardingSphere — для строгой атомарности нужен XA/2PC;
- Feign-интеграция со стороны individuals-api ещё не сделана;
- экспорт трасс в Tempo не настроен.
