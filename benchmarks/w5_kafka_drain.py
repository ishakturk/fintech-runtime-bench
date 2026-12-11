#!/usr/bin/env python3
"""
W5: Async Redpanda Clearing Stream Seeder & Drain Monitor.

1. `--seed`: Pre-loads N (default 200,000) realistic clearing JSON events into
   `payments.clearing.in` in Redpanda.
2. `--monitor`: Polls the running `APP_MODE=consumer` service's `/metrics`
   endpoint for `clearing_messages_processed_total` until target count is reached,
   recording wall time and sustained msgs/sec.
"""

import argparse
import json
import re
import time
import uuid
from pathlib import Path

import httpx
from kafka import KafkaProducer

CURRENCIES = ["USD", "EUR", "GBP", "TRY"]
COUNTERPARTIES = [
    "ACME LOGISTICS LTD",
    "GLOBAL RETAIL CORP",
    "SANCTIONED ENTITY ALPHA",
    "HIGH RISK ENTITY BETA",
    "NORDIC PAYMENTS AB",
    "ANATOLIA TRADE AS",
]


def seed_topic(brokers: str, topic: str, count: int) -> dict:
    # Ensure topic partition leaders are fully elected after recreation
    time.sleep(2.0)
    producer = KafkaProducer(
        bootstrap_servers=brokers.split(","),
        acks="all",
        retries=5,
        linger_ms=20,
        batch_size=131072,
    )
    t0 = time.perf_counter()
    delivered = 0
    errors = 0

    def on_ok(_meta):
        nonlocal delivered
        delivered += 1

    def on_err(_exc):
        nonlocal errors
        errors += 1

    for i in range(count):
        src = CURRENCIES[i % 4]
        dst = CURRENCIES[(i + 1) % 4] if i % 3 == 0 else src
        payload = {
            "transfer_id": str(uuid.uuid4()),
            "source_currency": src,
            "target_currency": dst,
            "amount": f"{50 + (i % 5000)}.25",
            "counterparty_name": COUNTERPARTIES[i % len(COUNTERPARTIES)],
            "iban": f"XX99SANC{i:010d}" if i % 50 == 0 else f"US42BANK{i:010d}",
        }
        producer.send(topic, value=json.dumps(payload).encode("utf-8")).add_callback(on_ok).add_errback(on_err)
        if (i + 1) % 50000 == 0:
            producer.flush()
    producer.flush()
    producer.close()
    if errors > 0 or delivered != count:
        raise RuntimeError(f"Kafka seed incomplete: delivered={delivered}, errors={errors}, expected={count}")
    elapsed = time.perf_counter() - t0
    result = {"seeded": delivered, "seed_seconds": round(elapsed, 3)}
    print(json.dumps(result))
    return result


def read_counter(metrics_url: str) -> float:
    r = httpx.get(metrics_url, timeout=3.0)
    r.raise_for_status()
    for line in r.text.splitlines():
        if line.startswith("#"):
            continue
        m = re.match(r"^clearing_messages_processed_total(?:\{[^}]*\})?\s+([0-9.eE+-]+)", line)
        if m:
            return float(m.group(1))
    return 0.0


def monitor_drain(service_url: str, target_count: int, timeout_s: float, output_path: Path) -> dict:
    health_url = f"{service_url.rstrip('/')}/health"
    metrics_url = f"{service_url.rstrip('/')}/metrics"

    # Wait for service health
    deadline = time.time() + 60.0
    while time.time() < deadline:
        try:
            if httpx.get(health_url, timeout=2.0).status_code == 200:
                break
        except Exception:
            pass
        time.sleep(0.05)

    t_start = time.perf_counter()
    c_first = None
    t_first = None
    c_last = 0.0
    t_last = t_start
    monitor_deadline = time.time() + timeout_s

    while time.time() < monitor_deadline:
        try:
            current = read_counter(metrics_url)
        except Exception:
            time.sleep(0.05)
            continue

        now = time.perf_counter()
        c_last = current
        t_last = now

        if current > 0 and c_first is None:
            c_first = current
            t_first = now

        if current >= target_count:
            break
        time.sleep(0.1)

    # If consumer started draining before first poll, measure pure steady-state drain rate
    # from (t_first, c_first) -> (t_last, c_last); if it finished in a single poll interval,
    # fall back to (t_start, 0) -> (t_last, c_last).
    if c_first is not None and t_first is not None and (t_last - t_first) >= 0.25 and (c_last - c_first) > 0:
        elapsed = t_last - t_first
        rate = (c_last - c_first) / elapsed
        total_elapsed = t_last - t_start
    else:
        total_elapsed = max(0.05, t_last - t_start)
        rate = c_last / total_elapsed

    result = {
        "target_messages": target_count,
        "processed_messages": int(c_last),
        "drain_seconds": round(total_elapsed, 3),
        "messages_per_second": round(rate, 2),
        "completed": c_last >= target_count,
    }
    output_path.parent.mkdir(parents=True, exist_ok=True)
    output_path.write_text(json.dumps(result, indent=2), encoding="utf-8")
    print(json.dumps(result))
    return result


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("--seed", action="store_true")
    p.add_argument("--monitor", action="store_true")
    p.add_argument("--brokers", default="redpanda:9092")
    p.add_argument("--topic", default="payments.clearing.in")
    p.add_argument("--count", type=int, default=200000)
    p.add_argument("--service-url", default="http://payment-service:8080")
    p.add_argument("--timeout", type=float, default=180.0)
    p.add_argument("--output", type=Path, default=Path("/results/w5_drain.json"))
    args = p.parse_args()

    if args.seed:
        seed_topic(args.brokers, args.topic, args.count)
    if args.monitor:
        monitor_drain(args.service_url, args.count, args.timeout, args.output)
