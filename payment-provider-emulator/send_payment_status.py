#!/usr/bin/env python3
"""Ручная отправка PaymentStatusUpdated в payment.status.updated (Avro + Apicurio).

Использование:
    python -u /app/send_payment_status.py <transactionUid> [SUCCESS|FAILED] [amount] [failureReason]

Скрипт регистрирует схему в Apicurio (ifExists=RETURN_OR_UPDATE), берёт фактический
globalId из ответа реестра и публикует сообщение с ключом = transactionUid.
"""
import json
import os
import struct
import sys
import urllib.request
from io import BytesIO

from confluent_kafka import Producer
from fastavro import parse_schema, schemaless_writer

BOOTSTRAP = os.getenv("KAFKA_BOOTSTRAP_SERVERS", "kafka:9092")
REGISTRY_URL = os.getenv("SCHEMA_REGISTRY_URL", "http://schema-registry:8080")
ARTIFACT_ID = "payment.status.updated-value"
TOPIC = os.getenv("PAYMENT_STATUS_UPDATED_TOPIC", "payment.status.updated")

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


def usage() -> None:
    print("usage: send_payment_status.py <transactionUid> [SUCCESS|FAILED] [amount] [failureReason]",
          file=sys.stderr)


def register_schema() -> int:
    url = f"{REGISTRY_URL}/apis/registry/v2/groups/default/artifacts?ifExists=RETURN_OR_UPDATE"
    request = urllib.request.Request(
        url,
        data=json.dumps(SCHEMA).encode("utf-8"),
        headers={
            "Content-Type": "application/json; artifactType=AVRO",
            "X-Registry-ArtifactId": ARTIFACT_ID,
        },
        method="POST",
    )
    with urllib.request.urlopen(request, timeout=10) as response:
        return int(json.load(response)["globalId"])


def main() -> int:
    if len(sys.argv) < 2 or not sys.argv[1].strip():
        usage()
        return 2

    transaction_id = sys.argv[1].strip()
    status = sys.argv[2].upper() if len(sys.argv) > 2 else "SUCCESS"
    amount = sys.argv[3] if len(sys.argv) > 3 else "100"
    failure_reason = sys.argv[4] if len(sys.argv) > 4 else None

    if status not in ("SUCCESS", "FAILED"):
        print(f"unknown status: {status}", file=sys.stderr)
        usage()
        return 2

    global_id = register_schema()
    parsed_schema = parse_schema(SCHEMA)
    value = {
        "transactionId": transaction_id,
        "status": status,
        "amount": str(amount),
        "failureReason": failure_reason,
    }
    buffer = BytesIO()
    schemaless_writer(buffer, parsed_schema, value)
    payload = b"\x00" + struct.pack(">Q", global_id) + buffer.getvalue()

    producer = Producer({"bootstrap.servers": BOOTSTRAP})
    producer.produce(TOPIC, key=transaction_id.encode("utf-8"), value=payload)
    remaining = producer.flush(10)
    if remaining:
        print(f"failed to publish: {remaining} message(s) not delivered", file=sys.stderr)
        return 1

    print(f"published {TOPIC}: key={transaction_id} schemaId={global_id} "
          f"status={status} amount={amount} failureReason={failure_reason}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
