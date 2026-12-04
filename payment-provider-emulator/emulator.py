import json
import os
import time

from confluent_kafka import Consumer, Producer

BOOTSTRAP = os.getenv("KAFKA_BOOTSTRAP_SERVERS", "kafka:9092")
DELAY = float(os.getenv("PAYMENT_DELAY_SECONDS", "3"))
FAIL_WITHDRAWAL = os.getenv("FAIL_WITHDRAWAL", "false").lower() == "true"

consumer = Consumer({
    "bootstrap.servers": BOOTSTRAP,
    "group.id": "payment-provider-emulator",
    "auto.offset.reset": "earliest",
    "enable.auto.commit": True,
})
consumer.subscribe(["deposit.requested", "withdrawal.requested"])

producer = Producer({"bootstrap.servers": BOOTSTRAP})

print(f"payment-provider-emulator started: delay={DELAY}s, fail_withdrawal={FAIL_WITHDRAWAL}", flush=True)


def send(topic, payload):
    producer.produce(topic, json.dumps(payload).encode("utf-8"))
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
    print(f"received {topic}: {transaction_id}, amount={amount}", flush=True)

    # Имитация внешней обработки платежа — видимая задержка.
    time.sleep(DELAY)

    if topic == "deposit.requested":
        result = {"transactionId": transaction_id, "status": "COMPLETED", "amount": amount}
        send("deposit.completed", result)
    elif FAIL_WITHDRAWAL:
        result = {
            "transactionId": transaction_id,
            "status": "FAILED",
            "amount": amount,
            "failureReason": "INSUFFICIENT_FUNDS_EXTERNAL",
        }
        send("withdrawal.failed", result)
    else:
        result = {"transactionId": transaction_id, "status": "COMPLETED", "amount": amount}
        send("withdrawal.completed", result)

    print(f"sent result for {transaction_id}: {result['status']}", flush=True)
