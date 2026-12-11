#!/usr/bin/env python3
"""
Fast PostgreSQL double-entry ledger seeder for W4 (End-of-Day Reconciliation).
Generates exact balanced ledger entries (100,000+ rows) in seconds so every
runtime runs W4 against the exact same database volume.
"""

import argparse
import uuid
import psycopg


def seed_eod_ledger(dsn: str, num_transfers: int = 33000) -> None:
    """
    Each domestic transfer writes 3 ledger rows (DEBIT src, CREDIT dst, CREDIT fee),
    so 33,334 transfers yields ~100,000+ balanced ledger entries.
    """
    with psycopg.connect(dsn) as conn:
        with conn.cursor() as cur:
            cur.execute("SELECT COUNT(*) FROM ledger_entries")
            existing = cur.fetchone()[0]
            if existing >= num_transfers * 3:
                print(f"Ledger already has {existing} entries; skipping seed.")
                return

            # Create 20 deterministic EOD customer accounts
            acct_ids = []
            eq_usd = "00000000-0000-0000-0000-000000000021"
            fee_usd = "00000000-0000-0000-0000-000000000001"
            initial = 10_000_000.00
            for i in range(20):
                aid = str(uuid.uuid4())
                acct_ids.append(aid)
                cur.execute(
                    """
                    INSERT INTO accounts (id, owner_name, iban, currency, account_type, balance, risk_tier)
                    VALUES (%s, %s, %s, 'USD', 'CUSTOMER', %s, 'STANDARD')
                    """,
                    (aid, f"EOD Seed Account {i}", f"US99EOD{uuid.uuid4().hex[:14].upper()}", initial),
                )
                cur.execute(
                    """
                    INSERT INTO ledger_entries (transfer_id, account_id, entry_type, leg_type, currency, amount)
                    VALUES (NULL, %s, 'DEBIT', 'OPENING', 'USD', %s),
                           (NULL, %s, 'CREDIT', 'OPENING', 'USD', %s)
                    """,
                    (eq_usd, initial, aid, initial),
                )

            balances = {aid: initial for aid in acct_ids}
            transfer_rows = []
            ledger_rows = []

            for i in range(num_transfers):
                src = acct_ids[i % len(acct_ids)]
                dst = acct_ids[(i + 1) % len(acct_ids)]
                tid = str(uuid.uuid4())
                amt = 50.00
                fee = 0.50
                balances[src] -= (amt + fee)
                balances[dst] += amt

                transfer_rows.append(
                    (tid, f"eod-seed-{tid}", src, dst, "USD", "USD", amt, fee, 1.0, amt, "SETTLED", 0, "APPROVE", 201)
                )
                ledger_rows.append((tid, src, "DEBIT", "PRINCIPAL", "USD", amt + fee))
                ledger_rows.append((tid, dst, "CREDIT", "PRINCIPAL", "USD", amt))
                ledger_rows.append((tid, fee_usd, "CREDIT", "FEE", "USD", fee))

            cur.executemany(
                """
                INSERT INTO transfers (
                    id, idempotency_key, from_account_id, to_account_id,
                    source_currency, target_currency, amount, fee, fx_rate, target_amount,
                    status, risk_score, risk_decision, response_status
                ) VALUES (%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s)
                """,
                transfer_rows,
            )
            cur.executemany(
                """
                INSERT INTO ledger_entries (transfer_id, account_id, entry_type, leg_type, currency, amount)
                VALUES (%s,%s,%s,%s,%s,%s)
                """,
                ledger_rows,
            )
            for aid, bal in balances.items():
                cur.execute("UPDATE accounts SET balance = %s WHERE id = %s", (round(bal, 2), aid))
        conn.commit()
    print(f"Seeded {num_transfers} transfers (~{num_transfers * 3} ledger entries) for W4 reconciliation.")


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("--dsn", default="postgresql://fintech:fintech@postgres:5432/fintech")
    p.add_argument("--transfers", type=int, default=33500)
    args = p.parse_args()
    seed_eod_ledger(args.dsn, args.transfers)
