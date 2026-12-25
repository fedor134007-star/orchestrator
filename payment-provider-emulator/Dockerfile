FROM python:3.12-slim

RUN pip install --no-cache-dir confluent-kafka==2.6.1 fastavro==1.10.0

WORKDIR /app
COPY emulator.py send_payment_status.py .

CMD ["python", "-u", "emulator.py"]
