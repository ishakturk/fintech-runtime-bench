"""
Shared Contract, Financial Invariant & Concurrency Verification Suite.

Every runtime implementation (Java 8, Java 21, Java 25, Go, Rust) MUST pass 100%
of these tests before being eligible for benchmark evaluation.
"""

import json
import os
import time
import uuid
from concurrent.futures import ThreadPoolExecutor, as_completed
from decimal import Decimal

import httpx
import psycopg
import pytest
from kafka import KafkaConsumer

BASE_URL = os.getenv("SERVICE_URL", "http://localhost:8080").rstrip("/")
DB_DSN = os.getenv(
    "DB_DSN",
    "postgresql://fintech:fintech@localhost:5432/fintech",
)
KAFKA_BROKERS = os.getenv("KAFKA_BROKERS", "localhost:19092").split(",")


def wait_for_service(timeout: float = 45.0) -> dict:
    deadline = time.time() + timeout
    last_err = None
    while time.time() < deadline:
        try:
            r = httpx.get(f"{BASE_URL}/health", timeout=2.0)
            if r.status_code == 200:
                return r.json()
        except Exception as exc:
            last_err = exc
        time.sleep(0.5)
    raise RuntimeError(f"Service at {BASE_URL} did not become healthy within {timeout}s: {last_err}")


@pytest.fixture(scope="session", autouse=True)
def ensure_healthy():
    return wait_for_service()


@pytest.fixture(scope="session")
def client():
    with httpx.Client(base_url=BASE_URL, timeout=15.0) as c:
        yield c


def create_account(
    client: httpx.Client,
    owner_name: str,
    currency: str = "USD",
    initial_balance: str = "10000.00",
    risk_tier: str = "STANDARD",
) -> dict:
    r = client.post(
        "/api/v1/accounts",
        json={
            "owner_name": owner_name,
            "currency": currency,
            "initial_balance": initial_balance,
            "risk_tier": risk_tier,
        },
    )
    assert r.status_code == 201, f"Expected 201, got {r.status_code}: {r.text}"
    return r.json()


def test_health_and_metrics(client: httpx.Client):
    h = client.get("/health")
    assert h.status_code == 200
    data = h.json()
    assert data["status"] == "UP"
    assert isinstance(data["runtime"], str) and len(data["runtime"]) > 0
    assert data["sanctions_loaded"] == 50000

    m = client.get("/metrics")
    assert m.status_code == 200
    assert len(m.text) > 50


def test_account_creation_and_statement(client: httpx.Client):
    acc = create_account(client, f"Alice {uuid.uuid4().hex[:8]}", "USD", "1250.50")
    assert acc["currency"] == "USD"
    assert acc["balance"] == "1250.50"
    assert acc["iban"]

    stmt = client.get(f"/api/v1/accounts/{acc['id']}/statement?limit=10&offset=0")
    assert stmt.status_code == 200
    body = stmt.json()
    assert body["account"]["id"] == acc["id"]
    assert body["account"]["balance"] == "1250.50"
    assert body["total_entries"] == 1
    assert len(body["entries"]) == 1
    assert body["entries"][0]["entry_type"] == "CREDIT"
    assert body["entries"][0]["leg_type"] == "OPENING"
    assert body["entries"][0]["amount"] == "1250.50"


def test_domestic_tiered_fees_and_half_even_rounding(client: httpx.Client):
    sender = create_account(client, "Fee Sender Corp", "USD", "200000.00")
    receiver = create_account(client, "Fee Receiver Corp", "USD", "0.00")

    cases = [
        # (amount, expected_fee, description)
        ("50.00", "0.50", "Tier 1 flat fee"),
        # 250 * 0.0025 = 0.625 -> HALF_EVEN rounds to 0.62 (NOT 0.63)
        ("250.00", "0.62", "Tier 2 HALF_EVEN down to even"),
        # 254 * 0.0025 = 0.635 -> HALF_EVEN rounds to 0.64
        ("254.00", "0.64", "Tier 2 HALF_EVEN up to even"),
        # 20000 * 0.0010 = 20.00
        ("20000.00", "20.00", "Tier 3 percentage"),
        # 60000 * 0.0010 = 60.00 -> capped at 50.00
        ("60000.00", "50.00", "Tier 3 max cap"),
    ]

    expected_sender_bal = Decimal("200000.00")
    expected_recv_bal = Decimal("0.00")

    for amt, expected_fee, desc in cases:
        r = client.post(
            "/api/v1/transfers",
            headers={"Idempotency-Key": f"fee-{uuid.uuid4()}"},
            json={
                "from_account_id": sender["id"],
                "to_account_id": receiver["id"],
                "amount": amt,
                "description": desc,
            },
        )
        assert r.status_code == 201, f"{desc}: got {r.status_code} {r.text}"
        tx = r.json()
        assert tx["fee"] == expected_fee, f"{desc}: expected fee {expected_fee}, got {tx['fee']}"
        assert tx["fx_rate"] == "1.000000"
        assert tx["target_amount"] == amt
        assert tx["status"] == "SETTLED"
        assert tx["risk_decision"] == "APPROVE"

        expected_sender_bal -= Decimal(amt) + Decimal(expected_fee)
        expected_recv_bal += Decimal(amt)

    s_stmt = client.get(f"/api/v1/accounts/{sender['id']}/statement").json()
    r_stmt = client.get(f"/api/v1/accounts/{receiver['id']}/statement").json()
    assert s_stmt["account"]["balance"] == f"{expected_sender_bal:.2f}"
    assert r_stmt["account"]["balance"] == f"{expected_recv_bal:.2f}"


def test_cross_currency_fx_and_fees(client: httpx.Client):
    usd_acc = create_account(client, "FX Sender USD", "USD", "5000.00")
    eur_acc = create_account(client, "FX Receiver EUR", "EUR", "100.00")

    # 1000.00 USD -> EUR @ 0.920000 => target 920.00 EUR, fee = 1000 * 0.0065 = 6.50 USD
    r1 = client.post(
        "/api/v1/transfers",
        headers={"Idempotency-Key": f"fx-{uuid.uuid4()}"},
        json={
            "from_account_id": usd_acc["id"],
            "to_account_id": eur_acc["id"],
            "amount": "1000.00",
        },
    )
    assert r1.status_code == 201, r1.text
    tx1 = r1.json()
    assert tx1["source_currency"] == "USD"
    assert tx1["target_currency"] == "EUR"
    assert tx1["fx_rate"] == "0.920000"
    assert tx1["fee"] == "6.50"
    assert tx1["target_amount"] == "920.00"
    assert tx1["risk_score"] >= 10  # cross-border adds +10

    # Small FX transfer: 50.00 * 0.0065 = 0.325 -> min fee 1.00 USD, target = 46.00 EUR
    r2 = client.post(
        "/api/v1/transfers",
        headers={"Idempotency-Key": f"fx-small-{uuid.uuid4()}"},
        json={
            "from_account_id": usd_acc["id"],
            "to_account_id": eur_acc["id"],
            "amount": "50.00",
        },
    )
    assert r2.status_code == 201, r2.text
    tx2 = r2.json()
    assert tx2["fee"] == "1.00"
    assert tx2["target_amount"] == "46.00"

    u_bal = client.get(f"/api/v1/accounts/{usd_acc['id']}/statement").json()["account"]["balance"]
    e_bal = client.get(f"/api/v1/accounts/{eur_acc['id']}/statement").json()["account"]["balance"]
    assert u_bal == "3942.50"  # 5000 - 1006.50 - 51.00
    assert e_bal == "1066.00"  # 100 + 920.00 + 46.00


def test_insufficient_funds_and_missing_idempotency(client: httpx.Client):
    low = create_account(client, "Low Balance User", "USD", "10.00")
    dst = create_account(client, "Target User", "USD", "0.00")

    r_missing = client.post(
        "/api/v1/transfers",
        json={"from_account_id": low["id"], "to_account_id": dst["id"], "amount": "5.00"},
    )
    assert r_missing.status_code == 400

    # 10.00 + 0.50 fee = 10.50 > 10.00 balance
    r_insuff = client.post(
        "/api/v1/transfers",
        headers={"Idempotency-Key": f"insuff-{uuid.uuid4()}"},
        json={"from_account_id": low["id"], "to_account_id": dst["id"], "amount": "10.00"},
    )
    assert r_insuff.status_code == 422
    assert client.get(f"/api/v1/accounts/{low['id']}/statement").json()["account"]["balance"] == "10.00"


def test_idempotency_storm(client: httpx.Client):
    src = create_account(client, "Idem Sender", "USD", "1000.00")
    dst = create_account(client, "Idem Receiver", "USD", "0.00")
    idem_key = f"storm-{uuid.uuid4()}"

    def send_once():
        with httpx.Client(base_url=BASE_URL, timeout=15.0) as c:
            return c.post(
                "/api/v1/transfers",
                headers={"Idempotency-Key": idem_key},
                json={"from_account_id": src["id"], "to_account_id": dst["id"], "amount": "100.00"},
            )

    with ThreadPoolExecutor(max_workers=20) as pool:
        responses = [f.result() for f in as_completed([pool.submit(send_once) for _ in range(20)])]

    assert all(r.status_code == 201 for r in responses), [r.status_code for r in responses]
    tx_ids = {r.json()["transfer_id"] for r in responses}
    assert len(tx_ids) == 1, f"Duplicate transfers created under concurrency: {tx_ids}"

    # Verify sequential replay sets header
    replay = client.post(
        "/api/v1/transfers",
        headers={"Idempotency-Key": idem_key},
        json={"from_account_id": src["id"], "to_account_id": dst["id"], "amount": "100.00"},
    )
    assert replay.status_code == 201
    assert replay.headers.get("X-Idempotency-Replayed", "").lower() == "true"
    assert replay.json()["transfer_id"] in tx_ids

    # Debited exactly once: 100.00 + 0.50 fee = 100.50
    src_bal = client.get(f"/api/v1/accounts/{src['id']}/statement").json()["account"]["balance"]
    dst_bal = client.get(f"/api/v1/accounts/{dst['id']}/statement").json()["account"]["balance"]
    assert src_bal == "899.50"
    assert dst_bal == "100.00"


def test_deadlock_free_opposing_concurrency(client: httpx.Client):
    acc_a = create_account(client, "Treasury Alpha", "USD", "50000.00")
    acc_b = create_account(client, "Treasury Beta", "USD", "50000.00")

    def transfer(src_id: str, dst_id: str, idx: int):
        with httpx.Client(base_url=BASE_URL, timeout=15.0) as c:
            return c.post(
                "/api/v1/transfers",
                headers={"Idempotency-Key": f"conc-{src_id[:6]}-{idx}-{uuid.uuid4().hex[:6]}"},
                json={"from_account_id": src_id, "to_account_id": dst_id, "amount": "10.00"},
            )

    tasks = []
    with ThreadPoolExecutor(max_workers=24) as pool:
        for i in range(30):
            tasks.append(pool.submit(transfer, acc_a["id"], acc_b["id"], i))
            tasks.append(pool.submit(transfer, acc_b["id"], acc_a["id"], i))
        results = [f.result() for f in as_completed(tasks)]

    bad = [(r.status_code, r.text) for r in results if r.status_code != 201]
    assert not bad, f"Failures/deadlocks during opposing concurrency: {bad[:5]}"

    bal_a = client.get(f"/api/v1/accounts/{acc_a['id']}/statement").json()["account"]["balance"]
    bal_b = client.get(f"/api/v1/accounts/{acc_b['id']}/statement").json()["account"]["balance"]
    # Each account sent 30 * (10.00 + 0.50) and received 30 * 10.00 => net -15.00 each
    assert bal_a == "49985.00", f"Lost update on A: {bal_a}"
    assert bal_b == "49985.00", f"Lost update on B: {bal_b}"


def test_sanctions_block_and_review(client: httpx.Client):
    src = create_account(client, "Regular Customer", "USD", "5000.00")
    dst = create_account(client, "Regular Merchant", "USD", "0.00")

    # BLOCKED by 50k sanctions watchlist (weight 100 -> risk_score 100 -> BLOCK)
    r_block = client.post(
        "/api/v1/transfers",
        headers={"Idempotency-Key": f"sanc-block-{uuid.uuid4()}"},
        json={
            "from_account_id": src["id"],
            "to_account_id": dst["id"],
            "amount": "200.00",
            "counterparty_name": "  sanctioned entity alpha  ",
        },
    )
    assert r_block.status_code == 422, r_block.text
    b_body = r_block.json()
    assert b_body["status"] == "BLOCKED"
    assert b_body["risk_decision"] == "BLOCK"
    assert b_body["risk_score"] >= 80

    # Balance must NOT change on BLOCK
    assert client.get(f"/api/v1/accounts/{src['id']}/statement").json()["account"]["balance"] == "5000.00"

    # REVIEW by watchlist (weight 60 -> risk_score 60 -> FLAGGED_SETTLED)
    r_review = client.post(
        "/api/v1/transfers",
        headers={"Idempotency-Key": f"sanc-rev-{uuid.uuid4()}"},
        json={
            "from_account_id": src["id"],
            "to_account_id": dst["id"],
            "amount": "100.00",
            "counterparty_name": "HIGH RISK ENTITY BETA",
        },
    )
    assert r_review.status_code == 201, r_review.text
    rev_body = r_review.json()
    assert rev_body["status"] == "FLAGGED_SETTLED"
    assert rev_body["risk_decision"] == "REVIEW"
    assert 50 <= rev_body["risk_score"] < 80


def test_eod_reconciliation_zero_sum_invariant(client: httpx.Client):
    r = client.post("/api/v1/reconciliation/run", json={"max_entries": 200000})
    assert r.status_code == 200, r.text
    rec = r.json()
    assert rec["all_balanced"] is True, f"Ledger unbalanced: {rec}"
    assert rec["mismatched_accounts"] == 0, f"Account balance mismatch: {rec}"
    assert rec["entries_processed"] > 0
    assert rec["accounts_checked"] > 0
    for c in rec["currencies"]:
        assert c["balanced"] is True
        assert c["total_debits"] == c["total_credits"]


def test_outbox_delivery_to_redpanda():
    # Give background outbox worker up to 5 seconds to flush unpublished events
    deadline = time.time() + 8.0
    unpublished = -1
    published = 0
    while time.time() < deadline:
        with psycopg.connect(DB_DSN) as conn:
            with conn.cursor() as cur:
                cur.execute(
                    "SELECT COUNT(*) FILTER (WHERE published_at IS NULL), "
                    "COUNT(*) FILTER (WHERE published_at IS NOT NULL) FROM outbox_events"
                )
                unpublished, published = cur.fetchone()
        if published > 0 and unpublished == 0:
            break
        time.sleep(0.5)

    assert published > 0, "Expected outbox events to be published"
    assert unpublished == 0, f"Found {unpublished} unpublished outbox events after timeout"

    consumer = KafkaConsumer(
        "payments.settled",
        "payments.flagged",
        bootstrap_servers=KAFKA_BROKERS,
        auto_offset_reset="earliest",
        enable_auto_commit=False,
        consumer_timeout_ms=4000,
        value_deserializer=lambda v: json.loads(v.decode("utf-8")),
    )
    topics_seen = set()
    for msg in consumer:
        topics_seen.add(msg.topic)
        assert "transfer_id" in msg.value
        if {"payments.settled", "payments.flagged"}.issubset(topics_seen):
            break
    consumer.close()
    assert "payments.settled" in topics_seen, f"Missing settled events; saw {topics_seen}"
    assert "payments.flagged" in topics_seen, f"Missing flagged events; saw {topics_seen}"
