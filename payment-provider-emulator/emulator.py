import json
import os
import time
import urllib.request

from confluent_kafka import Consumer, Producer
from fastavro import parse_schema, schemaless_writer
from io import BytesIO

BOOTSTRAP = os.getenv("KAFKA_BOOTSTRAP_SERVERS", "kafka:9092")
DELAY = float(os.getenv("PAYMENT_DELAY_SECONDS", "3"))
FAIL_WITHDRAWAL = os.getenv("FAIL_WITHDRAWAL", "false").lower() == "true"
REGISTRY_URL = os.getenv("SCHEMA_REGISTRY_URL", "http://schema-registry:8080")
RESULT_TOPIC = os.getenv("PAYMENT_STATUS_UPDATED_TOPIC", "payment.status.updated")

SCHEMA = {
    "type": "record",
    "name": "PaymentStatusUpdated",
    "namespace": "com.example.transaction_service.messaging.avro",
    "fields": [
        {"name": "transactionId", "type": "string"},
        {"name": "status", "type": {"type": "enum", "name": "PaymentStatus",
                                   "symbols": ["SUCCESS", "FAILED"]}},
        {"name": "amount", "type": "string"},
        {"name": "failureReason", "type": ["null", "string"], "default": None},
    ],
}
PARSED_SCHEMA = parse_schema(SCHEMA)

# Каждый запуск — новая группа и чтение с начала: финализация в transaction-service
# идемпотентна, повторная обработка бэклога безопасна (и чинит зависшие offset'ы).
GROUP_ID = os.getenv("KAFKA_GROUP_ID", "payment-provider-emulator") + "-" + os.urandom(4).hex()

consumer = Consumer({
    "bootstrap.servers": BOOTSTRAP,
    "group.id": GROUP_ID,
    "auto.offset.reset": "earliest",
    "enable.auto.commit": False,
})
consumer.subscribe(["deposit.requested", "withdrawal.requested"])

producer = Producer({"bootstrap.servers": BOOTSTRAP})


def register_schema():
    """Регистрируем схему в Apicurio под id payment.status.updated-value."""
    url = (f"{REGISTRY_URL}/apis/registry/v2/groups/default/artifacts"
           f"?ifExists=RETURN_OR_UPDATE")
    for attempt in range(1, 31):
        try:
            request = urllib.request.Request(
                url,
                data=json.dumps(SCHEMA).encode("utf-8"),
                headers={
                    "Content-Type": "application/json; artifactType=AVRO",
                    "X-Registry-ArtifactId": "payment.status.updated-value",
                },
                method="POST",
            )
            with urllib.request.urlopen(request, timeout=5) as response:
                return int(json.load(response)["globalId"])
        except Exception as exc:  # noqa: BLE001
            print(f"registry not ready ({attempt}): {exc}", flush=True)
            time.sleep(2)
    raise RuntimeError("schema registry недоступен")


GLOBAL_ID = register_schema()
print(f"payment-provider-emulator started: delay={DELAY}s, "
      f"fail_withdrawal={FAIL_WITHDRAWAL}, globalId={GLOBAL_ID}", flush=True)


def traceparent_from(message):
    """W3C traceparent из заголовка входного сообщения (для продолжения трассы)."""
    for name, value in (message.headers() or []):
        if name == "traceparent" and value:
            return value.decode("utf-8") if isinstance(value, bytes) else value
    return None


def send_status(transaction_id, status, amount, failure_reason=None, traceparent=None):
    """PaymentStatusUpdated в общую тему payment.status.updated (Avro, globalId)."""
    value = {
        "transactionId": transaction_id,
        "status": status,
        "amount": str(amount),
        "failureReason": failure_reason,
    }
    buffer = BytesIO()
    schemaless_writer(buffer, PARSED_SCHEMA, value)
    payload = b"\x00" + GLOBAL_ID.to_bytes(8, "big") + buffer.getvalue()
    headers = [("traceparent", traceparent.encode("utf-8"))] if traceparent else None
    producer.produce(RESULT_TOPIC, payload, headers=headers)
    producer.flush()


while True:
    message = consumer.poll(1.0)
    if message is None:
        continue
    if message.error():
        print(f"consumer error: {message.error()}", flush=True)
        continue

    try:
        event = json.loads(message.value().decode("utf-8"))
    except Exception as exc:  # noqa: BLE001
        print(f"bad payload: {exc}", flush=True)
        continue

    topic = message.topic()
    transaction_id = event.get("transactionId")
    amount = event.get("amount")
    traceparent = traceparent_from(message)
    print(f"received {topic}: {transaction_id}, amount={amount}", flush=True)

    # Имитация внешней обработки платежа — видимая задержка.
    time.sleep(DELAY)

    if topic == "deposit.requested":
        send_status(transaction_id, "SUCCESS", amount, traceparent=traceparent)
    elif FAIL_WITHDRAWAL:
        send_status(transaction_id, "FAILED", amount, "INSUFFICIENT_FUNDS_EXTERNAL", traceparent=traceparent)
    else:
        send_status(transaction_id, "SUCCESS", amount, traceparent=traceparent)

    print(f"sent PaymentStatusUpdated for {transaction_id}", flush=True)
