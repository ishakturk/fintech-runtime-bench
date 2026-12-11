# Shared Financial Business Rules & Implementation Contract

All five runtime implementations (`java-8-spring`, `java-21-spring`, `java-25-spring`, `go-service`, `rust-service`) **must** follow these rules identically so that every benchmark comparison is strictly apples-to-apples.

---

## 1. Currencies & Exact Monetary Arithmetic
- Supported currencies: `USD`, `EUR`, `GBP`, `TRY`.
- **No floating-point math** for monetary amounts, fees, or FX conversions.
  - Java: `java.math.BigDecimal` with `RoundingMode.HALF_EVEN`
  - Go: `github.com/shopspring/decimal` with `RoundBank(2)`
  - Rust: `rust_decimal::Decimal` with `RoundingStrategy::MidpointNearestEven`
- JSON formatting:
  - Monetary amounts are serialized as decimal strings with **exactly 2 decimal places** (e.g., `"100.00"`, `"12.50"`).
  - FX rates are serialized as decimal strings with **exactly 6 decimal places** (e.g., `"0.920000"`).

---

## 2. System Accounts & Strict Double-Entry Invariants

Every monetary movement in the system creates balanced `ledger_entries` such that **per currency**:
$$\sum \text{DEBIT} = \sum \text{CREDIT}$$

Fixed system account UUIDs seeded in `001_init.sql`:

| Account Type | USD | EUR | GBP | TRY |
| :--- | :--- | :--- | :--- | :--- |
| `FEE_REVENUE` | `00000000-0000-0000-0000-000000000001` | `...0002` | `...0003` | `...0004` |
| `FX_LIQUIDITY` | `00000000-0000-0000-0000-000000000011` | `...0012` | `...0013` | `...0014` |
| `EQUITY_FUNDING` | `00000000-0000-0000-0000-000000000021` | `...0022` | `...0023` | `...0024` |

### Lock Strategy (Deadlock-Free & Contention-Safe)
- **Customer accounts** (`account_type = 'CUSTOMER'`) have a live `balance` column updated inside an ACID transaction.
- When transferring between two customer accounts `A` and `B` (`A != B`), lock **only** those two customer rows using `SELECT ... FROM accounts WHERE id IN ($1, $2) ORDER BY id ASC FOR UPDATE` (sorted UUID order prevents deadlocks under opposing `A↔B` load).
- **System accounts** (`FEE_REVENUE`, `FX_LIQUIDITY`, `EQUITY_FUNDING`) are **never row-locked** on transfers; they receive append-only `ledger_entries` so global system accounts do not artificially serialize unrelated customer traffic.

### Ledger Entry Legs
1. **Account Creation (`initial_balance > 0.00`):**
   - `DEBIT` `EQUITY_FUNDING[currency]` for `initial_balance`
   - `CREDIT` `new_account` for `initial_balance`
2. **Same-Currency Transfer (`source_currency == target_currency`):**
   - `DEBIT` `from_account` for `amount + fee`
   - `CREDIT` `to_account` for `amount`
   - `CREDIT` `FEE_REVENUE[source_currency]` for `fee`
3. **Cross-Currency FX Transfer (`source_currency != target_currency`):**
   - Source currency leg (`source_currency`):
     - `DEBIT` `from_account` for `amount + fee`
     - `CREDIT` `FX_LIQUIDITY[source_currency]` for `amount`
     - `CREDIT` `FEE_REVENUE[source_currency]` for `fee`
   - Target currency leg (`target_currency`):
     - `DEBIT` `FX_LIQUIDITY[target_currency]` for `target_amount`
     - `CREDIT` `to_account` for `target_amount`

---

## 3. Tiered Fee & FX Rules

Given `amount > 0.00` (in `source_currency`):

### Fee Schedule (rounded to 2 decimal places, `HALF_EVEN`)
- **Domestic (`source_currency == target_currency`):**
  - `amount <= 100.00`: flat `0.50`
  - `100.00 < amount <= 10000.00`: `max(0.50, round_half_even(amount * 0.0025, 2))`
  - `amount > 10000.00`: `min(50.00, round_half_even(amount * 0.0010, 2))`
- **Cross-Currency FX (`source_currency != target_currency`):**
  - `clamp(round_half_even(amount * 0.0065, 2), min=1.00, max=100.00)`

### FX Conversion
- Fetch `rate` from Redis key `fx:{source}:{target}` (TTL 60s); on cache miss, load from `fx_rates` table in PostgreSQL and populate Redis.
- `target_amount = round_half_even(amount * rate, 2)`
- `total_debit = amount + fee` (sender must have `balance >= total_debit`, else HTTP `422` with `INSUFFICIENT_FUNDS`).

---

## 4. Inline Sanctions Screening & Real-Time Risk Scoring

### In-Memory 50,000-Entry Sanctions Watchlist
- Loaded once at startup from `SANCTIONS_FILE` (default `/data/sanctions_watchlist.csv`).
- CSV columns: `entity_id,normalized_name,iban_prefix,country_code,risk_weight`.
- Normalize input text by trimming whitespace, collapsing spaces, and uppercasing.
- Check:
  1. `from_account.owner_name`
  2. `to_account.owner_name`
  3. Optional `counterparty_name` field in transfer request
  4. `from_account.iban` / `to_account.iban` prefix matches if non-empty
- Take the maximum `risk_weight` among all matched entries (`0` if no match).

### Risk Score (`0..100`)
- `sanctions_score`:
  - `100` if matched `risk_weight >= 90`
  - `60` if `50 <= risk_weight < 90`
  - `0` otherwise
- `velocity_score`:
  - Increment Redis counter `vel:{from_account_id}` (`INCR`; if result is `1`, set `EXPIRE 60`).
  - If `count > RISK_VELOCITY_LIMIT` (env var, default `50`), add `35`.
- `amount_score`:
  - If `(source_currency == 'TRY' && amount >= 1500000.00)` or `(source_currency != 'TRY' && amount >= 50000.00)`, add `25`.
- `cross_border_score`:
  - If `source_currency != target_currency`, add `10`.
- `risk_score = min(100, sanctions_score + velocity_score + amount_score + cross_border_score)`.

### Risk Decisions
- `risk_score >= 80` → `BLOCK`:
  - HTTP `422 Unprocessable Entity`
  - No account balance changes, no `ledger_entries`.
  - Persist transfer row with `status = 'BLOCKED'`, `risk_decision = 'BLOCK'`, and insert `outbox_events` row for topic `payments.flagged`.
- `50 <= risk_score < 80` → `REVIEW`:
  - HTTP `201 Created`
  - Settle transfer atomically with `status = 'FLAGGED_SETTLED'`, `risk_decision = 'REVIEW'`.
  - Insert `outbox_events` rows for **both** `payments.settled` and `payments.flagged`.
- `risk_score < 50` → `APPROVE`:
  - HTTP `201 Created`
  - Settle transfer atomically with `status = 'SETTLED'`, `risk_decision = 'APPROVE'`.
  - Insert `outbox_events` row for `payments.settled`.

---

## 5. Idempotency-Key Rules
- `Idempotency-Key` header is **required** on `POST /api/v1/transfers` (HTTP `400` if blank/missing).
- Fast path: check Redis `idem:{key}` → if present, return cached HTTP status & JSON body with response header `X-Idempotency-Replayed: true`.
- Concurrency safety net: `transfers.idempotency_key` has a `UNIQUE` constraint in PostgreSQL. If a concurrent duplicate request triggers a unique-constraint violation (or finds an existing row), reconstruct and return the exact same HTTP status & JSON body with `X-Idempotency-Replayed: true` (zero double-debits).
- On first completion (`201` or blocked `422`), cache `{status, body}` in Redis `idem:{key}` with TTL `3600` seconds.

---

## 6. End-of-Day Reconciliation (`POST /api/v1/reconciliation/run`)
- Must perform aggregation **in application memory** (not via a single SQL `GROUP BY` query) to benchmark realistic heap/object-graph allocation and garbage collection behavior:
  1. Fetch all `CUSTOMER` accounts into memory.
  2. Fetch `ledger_entries` (up to optional `max_entries`, default `200000`) into memory as domain objects.
  3. Iterate in memory to compute per-currency `total_debits`, `total_credits`, `balanced`, and per-customer-account `computed_balance` vs `stored_balance`.
  4. Return structured reconciliation summary including `duration_ms`.

---

## 7. Transactional Outbox & Async Clearing Consumer
- **API Mode (`APP_MODE=api`, default):**
  - Background worker polls `outbox_events WHERE published_at IS NULL ORDER BY id ASC LIMIT 100 FOR UPDATE SKIP LOCKED` every `200ms`, publishes payload to the row's `topic` in Redpanda (`payments.settled` or `payments.flagged`), and updates `published_at = NOW()`.
- **Consumer Mode (`APP_MODE=consumer`):**
  - Consumes JSON messages from Redpanda topic `payments.clearing.in` (group ID from `KAFKA_GROUP_ID`, default `clearing-worker`).
  - Deserializes each clearing event, runs the in-memory 50k sanctions check + fee calculation check, increments Prometheus counter `clearing_messages_processed_total`, and commits offsets in batches.
  - Still exposes `GET /health` and `GET /metrics` on `PORT` (`8080`) so the benchmark harness can monitor drain completion (`clearing_messages_processed_total`) and RSS/GC metrics.

---

## 8. Shared Environment Variables & Resource Pools
Every service must honor these exact environment variables:
- `PORT` (default `8080`)
- `APP_MODE` (`api` | `consumer`, default `api`)
- `DB_HOST`, `DB_PORT` (default `5432`), `DB_NAME` (default `fintech`), `DB_USER` (default `fintech`), `DB_PASSWORD` (default `fintech`), `DB_MAX_CONNS` (default `25`)
- `REDIS_HOST`, `REDIS_PORT` (default `6379`)
- `KAFKA_BROKERS` (default `redpanda:9092`), `KAFKA_GROUP_ID` (default `clearing-worker`)
- `SANCTIONS_FILE` (default `/data/sanctions_watchlist.csv`)
- `RISK_VELOCITY_LIMIT` (default `50`)
- `OUTBOX_ENABLED` (`true` | `false`, default `true`)
