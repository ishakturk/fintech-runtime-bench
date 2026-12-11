use std::collections::{BTreeMap, HashMap};
use std::str::FromStr;
use std::sync::{
    atomic::{AtomicUsize, Ordering},
    Arc,
};
use std::time::Instant;

use axum::{
    body::Bytes,
    extract::{Path, Query, State},
    http::{header::HeaderName, HeaderMap, HeaderValue, StatusCode},
    response::{IntoResponse, Response},
    Json,
};
use chrono::{DateTime, Utc};
use redis::{aio::MultiplexedConnection, AsyncCommands};
use rust_decimal::Decimal;
use rust_decimal_macros::dec;
use serde::Deserialize;
use sqlx::{FromRow, PgPool};
use uuid::Uuid;

use crate::{
    config::Config,
    error::{AppError, AppJson},
    ledger::{calculate_fee, convert_fx, evaluate_risk, RiskDecision},
    metrics::Metrics,
    models::{
        equity_funding_account_id, fee_revenue_account_id, format_money, format_rate,
        fx_liquidity_account_id, generate_iban, parse_money_str, round_money, round_rate,
        validate_currency, validate_risk_tier, AccountResponse, CachedIdempotencyResponse,
        CreateAccountRequest, CreateTransferRequest, CurrencySummary, HealthResponse,
        LedgerEntryItem, ReconciliationRequest, ReconciliationResponse, StatementResponse,
        TransferResponse,
    },
    sanctions::SanctionsIndex,
};

const IDEM_TTL_SECONDS: u64 = 3600;
const FX_TTL_SECONDS: u64 = 60;
const VELOCITY_TTL_SECONDS: i64 = 60;
const DEFAULT_RECON_MAX_ENTRIES: i64 = 200_000;
const MAX_RECON_ENTRIES: i64 = 500_000;

static HEADER_IDEM_REPLAYED: HeaderName = HeaderName::from_static("x-idempotency-replayed");

#[derive(Clone)]
pub struct RedisPool {
    conns: Arc<Vec<MultiplexedConnection>>,
    next: Arc<AtomicUsize>,
}

impl RedisPool {
    pub fn new(conns: Vec<MultiplexedConnection>) -> Self {
        Self {
            conns: Arc::new(conns),
            next: Arc::new(AtomicUsize::new(0)),
        }
    }

    pub fn get(&self) -> MultiplexedConnection {
        let idx = self.next.fetch_add(1, Ordering::Relaxed) % self.conns.len();
        self.conns[idx].clone()
    }
}

pub struct AppState {
    pub config: Config,
    pub db: Option<PgPool>,
    pub redis: Option<RedisPool>,
    pub sanctions: Arc<SanctionsIndex>,
    pub metrics: Arc<Metrics>,
}

impl AppState {
    fn db(&self) -> Result<&PgPool, AppError> {
        self.db
            .as_ref()
            .ok_or_else(|| AppError::internal("Database pool is not initialized in this mode"))
    }

    fn redis(&self) -> Result<RedisPool, AppError> {
        self.redis
            .clone()
            .ok_or_else(|| AppError::internal("Redis connection is not initialized in this mode"))
    }
}

#[derive(Debug, FromRow)]
struct AccountRow {
    id: Uuid,
    owner_name: String,
    iban: String,
    currency: String,
    balance: Decimal,
    risk_tier: String,
    created_at: DateTime<Utc>,
}

impl AccountRow {
    fn into_response(self) -> AccountResponse {
        AccountResponse {
            id: self.id,
            owner_name: self.owner_name,
            iban: self.iban,
            currency: self.currency.trim().to_string(),
            balance: format_money(self.balance),
            risk_tier: self.risk_tier,
            created_at: self.created_at,
        }
    }
}

#[derive(Debug, FromRow)]
struct LedgerEntryRow {
    id: i64,
    transfer_id: Option<Uuid>,
    account_id: Uuid,
    entry_type: String,
    leg_type: String,
    currency: String,
    amount: Decimal,
    created_at: DateTime<Utc>,
}

#[derive(Debug, FromRow)]
struct StoredTransferReplay {
    response_status: i32,
    response_body: Option<sqlx::types::Json<serde_json::Value>>,
}

#[derive(Debug, FromRow)]
struct ReconAccountRow {
    id: Uuid,
    balance: Decimal,
}

#[derive(Debug, FromRow)]
struct ReconLedgerRow {
    #[allow(dead_code)]
    id: i64,
    account_id: Uuid,
    entry_type: String,
    currency: String,
    amount: Decimal,
}

#[derive(Debug, Deserialize)]
pub struct StatementQuery {
    pub limit: Option<i64>,
    pub offset: Option<i64>,
}

// ============================================================================
// GET /health
// ============================================================================

pub async fn health(State(state): State<Arc<AppState>>) -> Json<HealthResponse> {
    Json(HealthResponse {
        status: "UP",
        runtime: state.config.runtime_name.clone(),
        sanctions_loaded: state.sanctions.len(),
    })
}

// ============================================================================
// POST /api/v1/accounts
// ============================================================================

pub async fn create_account(
    State(state): State<Arc<AppState>>,
    AppJson(req): AppJson<CreateAccountRequest>,
) -> Result<(StatusCode, Json<AccountResponse>), AppError> {
    let owner_name = req.owner_name.trim().to_string();
    if owner_name.is_empty() || owner_name.len() > 160 {
        return Err(AppError::bad_request(
            "INVALID_OWNER_NAME",
            "owner_name must be between 1 and 160 characters",
        ));
    }

    let currency = validate_currency(&req.currency)?;
    let initial_balance = parse_money_str(&req.initial_balance, true)?;
    let risk_tier = validate_risk_tier(req.risk_tier)?;
    let account_id = Uuid::new_v4();

    let iban = match req.iban {
        Some(raw) if !raw.trim().is_empty() => {
            let clean = raw.trim().to_uppercase();
            if clean.len() > 34 {
                return Err(AppError::bad_request(
                    "INVALID_IBAN",
                    "iban must not exceed 34 characters",
                ));
            }
            clean
        }
        _ => generate_iban(&currency, account_id),
    };

    let pool = state.db()?;
    let mut tx = pool.begin().await?;

    let created_at: DateTime<Utc> = match sqlx::query_scalar(
        r#"
        INSERT INTO accounts (id, owner_name, iban, currency, account_type, balance, risk_tier)
        VALUES ($1, $2, $3, $4, 'CUSTOMER', $5, $6)
        RETURNING created_at
        "#,
    )
    .bind(account_id)
    .bind(&owner_name)
    .bind(&iban)
    .bind(&currency)
    .bind(initial_balance)
    .bind(&risk_tier)
    .fetch_one(&mut *tx)
    .await
    {
        Ok(ts) => ts,
        Err(err) if is_unique_violation(&err) => {
            let _ = tx.rollback().await;
            return Err(AppError::conflict(
                "DUPLICATE_IBAN",
                format!("An account with IBAN '{iban}' already exists"),
            ));
        }
        Err(err) => return Err(err.into()),
    };

    if initial_balance > Decimal::ZERO {
        let equity_id = equity_funding_account_id(&currency)?;
        sqlx::query(
            r#"
            INSERT INTO ledger_entries (transfer_id, account_id, entry_type, leg_type, currency, amount)
            VALUES
                (NULL, $1, 'DEBIT', 'OPENING', $2, $3),
                (NULL, $4, 'CREDIT', 'OPENING', $2, $3)
            "#,
        )
        .bind(equity_id)
        .bind(&currency)
        .bind(initial_balance)
        .bind(account_id)
        .execute(&mut *tx)
        .await?;
    }

    tx.commit().await?;

    Ok((
        StatusCode::CREATED,
        Json(AccountResponse {
            id: account_id,
            owner_name,
            iban,
            currency,
            balance: format_money(initial_balance),
            risk_tier,
            created_at,
        }),
    ))
}

// ============================================================================
// POST /api/v1/transfers
// ============================================================================

pub async fn create_transfer(
    State(state): State<Arc<AppState>>,
    headers: HeaderMap,
    AppJson(req): AppJson<CreateTransferRequest>,
) -> Result<Response, AppError> {
    let idem_key = headers
        .get("Idempotency-Key")
        .and_then(|v| v.to_str().ok())
        .map(str::trim)
        .filter(|v| !v.is_empty())
        .ok_or_else(|| {
            AppError::bad_request(
                "MISSING_IDEMPOTENCY_KEY",
                "Idempotency-Key header is required",
            )
        })?
        .to_string();

    if idem_key.len() > 128 {
        return Err(AppError::bad_request(
            "INVALID_IDEMPOTENCY_KEY",
            "Idempotency-Key must not exceed 128 characters",
        ));
    }

    if req.from_account_id == req.to_account_id {
        return Err(AppError::bad_request(
            "SELF_TRANSFER",
            "from_account_id and to_account_id must be different",
        ));
    }

    let amount = parse_money_str(&req.amount, false)?;

    let counterparty_name = req
        .counterparty_name
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty());
    if let Some(ref cp) = counterparty_name {
        if cp.len() > 160 {
            return Err(AppError::bad_request(
                "INVALID_COUNTERPARTY_NAME",
                "counterparty_name must not exceed 160 characters",
            ));
        }
    }

    let description = req
        .description
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty());
    if let Some(ref desc) = description {
        if desc.len() > 255 {
            return Err(AppError::bad_request(
                "INVALID_DESCRIPTION",
                "description must not exceed 255 characters",
            ));
        }
    }

    let pool = state.db()?;
    let redis_conn = state.redis()?;

    // Fast path: check Redis idempotency cache first
    if let Some(cached) = get_cached_idempotency(&redis_conn, &idem_key).await {
        return Ok(build_transfer_response(cached.status, cached.body, true));
    }

    // Begin ACID transaction and lock both customer accounts in sorted UUID order
    let mut tx = pool.begin().await?;

    let accounts: Vec<AccountRow> = sqlx::query_as(
        r#"
        SELECT id, owner_name, iban, currency, balance, risk_tier, created_at
        FROM accounts
        WHERE id IN ($1, $2) AND account_type = 'CUSTOMER'
        ORDER BY id ASC
        FOR UPDATE
        "#,
    )
    .bind(req.from_account_id)
    .bind(req.to_account_id)
    .fetch_all(&mut *tx)
    .await?;

    if accounts.len() < 2 {
        let _ = tx.rollback().await;
        return Err(AppError::not_found(
            "ACCOUNT_NOT_FOUND",
            "One or both customer accounts were not found",
        ));
    }

    let mut accounts_iter = accounts.into_iter();
    let first = accounts_iter.next().unwrap();
    let second = accounts_iter.next().unwrap();
    let (from_account, to_account) = if first.id == req.from_account_id {
        (first, second)
    } else {
        (second, first)
    };

    // Check PostgreSQL idempotency inside the lock boundary to short-circuit concurrent retries
    if let Some(existing) = fetch_existing_transfer_tx(&mut tx, &idem_key).await? {
        let _ = tx.rollback().await;
        let status_u16 = u16::try_from(existing.response_status).unwrap_or(201);
        let body = existing
            .response_body
            .map(|j| j.0)
            .unwrap_or_else(|| serde_json::json!({}));
        cache_idempotency(&redis_conn, &idem_key, status_u16, &body).await;
        return Ok(build_transfer_response(status_u16, body, true));
    }

    let source_currency = from_account.currency.trim().to_string();
    let target_currency = to_account.currency.trim().to_string();

    // FX lookup & conversion
    let (fx_rate, target_amount) = if source_currency == target_currency {
        (dec!(1.000000), amount)
    } else {
        let rate = get_fx_rate(pool, &redis_conn, &source_currency, &target_currency).await?;
        let converted = convert_fx(amount, rate);
        if converted <= Decimal::ZERO {
            let _ = tx.rollback().await;
            return Err(AppError::bad_request(
                "AMOUNT_TOO_SMALL",
                "Converted target amount must be greater than zero",
            ));
        }
        (rate, converted)
    };

    let fee = calculate_fee(amount, &source_currency, &target_currency);

    // Inline 50k sanctions screening
    let mut names_to_screen: Vec<&str> = vec![
        from_account.owner_name.as_str(),
        to_account.owner_name.as_str(),
    ];
    if let Some(ref cp) = counterparty_name {
        names_to_screen.push(cp.as_str());
    }
    let ibans_to_screen = [from_account.iban.as_str(), to_account.iban.as_str()];
    let sanctions_weight = state
        .sanctions
        .max_risk_weight(&names_to_screen, &ibans_to_screen);

    // Velocity counter in Redis (INCR + EXPIRE 60 on first hit)
    let velocity_count = increment_velocity(&redis_conn, from_account.id).await;

    let risk = evaluate_risk(
        sanctions_weight,
        velocity_count,
        state.config.risk_velocity_limit,
        amount,
        &source_currency,
        &target_currency,
    );

    let transfer_id = Uuid::new_v4();
    let now = Utc::now();

    // Handle BLOCK decision (422, no balance change, no ledger entries, persist transfer + outbox)
    if risk.decision == RiskDecision::Block {
        let response_dto = TransferResponse {
            transfer_id,
            idempotency_key: idem_key.clone(),
            from_account_id: from_account.id,
            to_account_id: to_account.id,
            source_currency: source_currency.clone(),
            target_currency: target_currency.clone(),
            amount: format_money(amount),
            fee: format_money(fee),
            fx_rate: format_rate(fx_rate),
            target_amount: format_money(target_amount),
            status: risk.decision.transfer_status().to_string(),
            risk_score: risk.risk_score,
            risk_decision: risk.decision.as_str().to_string(),
            reason: Some("Transfer blocked by sanctions/risk engine".to_string()),
            created_at: now,
        };
        let response_json = serde_json::to_value(&response_dto)
            .map_err(|e| AppError::internal(format!("Failed to serialize transfer: {e}")))?;

        let insert_res = sqlx::query(
            r#"
            INSERT INTO transfers (
                id, idempotency_key, from_account_id, to_account_id,
                source_currency, target_currency, amount, fee, fx_rate, target_amount,
                status, risk_score, risk_decision, counterparty_name, description,
                response_status, response_body, created_at
            )
            VALUES (
                $1, $2, $3, $4,
                $5, $6, $7, $8, $9, $10,
                $11, $12, $13, $14, $15,
                $16, $17, $18
            )
            "#,
        )
        .bind(transfer_id)
        .bind(&idem_key)
        .bind(from_account.id)
        .bind(to_account.id)
        .bind(&source_currency)
        .bind(&target_currency)
        .bind(amount)
        .bind(fee)
        .bind(fx_rate)
        .bind(target_amount)
        .bind(risk.decision.transfer_status())
        .bind(risk.risk_score)
        .bind(risk.decision.as_str())
        .bind(&counterparty_name)
        .bind(&description)
        .bind(422i32)
        .bind(sqlx::types::Json(&response_json))
        .bind(now)
        .execute(&mut *tx)
        .await;

        if let Err(err) = insert_res {
            let _ = tx.rollback().await;
            if is_unique_violation(&err) {
                return replay_from_db(pool, &redis_conn, &idem_key).await;
            }
            return Err(err.into());
        }

        sqlx::query(
            r#"
            INSERT INTO outbox_events (aggregate_id, topic, event_type, payload)
            VALUES ($1, 'payments.flagged', 'TRANSFER_BLOCKED', $2)
            "#,
        )
        .bind(transfer_id)
        .bind(sqlx::types::Json(&response_json))
        .execute(&mut *tx)
        .await?;

        tx.commit().await?;

        cache_idempotency(&redis_conn, &idem_key, 422, &response_json).await;
        return Ok(build_transfer_response(422, response_json, false));
    }

    // Balance check for APPROVE / REVIEW
    let total_debit = round_money(amount + fee);
    if from_account.balance < total_debit {
        let _ = tx.rollback().await;
        return Err(AppError::unprocessable(
            "INSUFFICIENT_FUNDS",
            format!(
                "Insufficient balance: available {}, required {}",
                format_money(from_account.balance),
                format_money(total_debit)
            ),
        ));
    }

    // Update customer balances atomically
    sqlx::query("UPDATE accounts SET balance = balance - $1, updated_at = NOW() WHERE id = $2")
        .bind(total_debit)
        .bind(from_account.id)
        .execute(&mut *tx)
        .await?;

    sqlx::query("UPDATE accounts SET balance = balance + $1, updated_at = NOW() WHERE id = $2")
        .bind(target_amount)
        .bind(to_account.id)
        .execute(&mut *tx)
        .await?;

    let reason = if risk.decision == RiskDecision::Review {
        Some("Flagged for compliance review".to_string())
    } else {
        None
    };

    let response_dto = TransferResponse {
        transfer_id,
        idempotency_key: idem_key.clone(),
        from_account_id: from_account.id,
        to_account_id: to_account.id,
        source_currency: source_currency.clone(),
        target_currency: target_currency.clone(),
        amount: format_money(amount),
        fee: format_money(fee),
        fx_rate: format_rate(fx_rate),
        target_amount: format_money(target_amount),
        status: risk.decision.transfer_status().to_string(),
        risk_score: risk.risk_score,
        risk_decision: risk.decision.as_str().to_string(),
        reason,
        created_at: now,
    };

    let response_json = serde_json::to_value(&response_dto)
        .map_err(|e| AppError::internal(format!("Failed to serialize transfer: {e}")))?;

    // Insert transfer record (UNIQUE idempotency_key safety net)
    let insert_res = sqlx::query(
        r#"
        INSERT INTO transfers (
            id, idempotency_key, from_account_id, to_account_id,
            source_currency, target_currency, amount, fee, fx_rate, target_amount,
            status, risk_score, risk_decision, counterparty_name, description,
            response_status, response_body, created_at
        )
        VALUES (
            $1, $2, $3, $4,
            $5, $6, $7, $8, $9, $10,
            $11, $12, $13, $14, $15,
            $16, $17, $18
        )
        "#,
    )
    .bind(transfer_id)
    .bind(&idem_key)
    .bind(from_account.id)
    .bind(to_account.id)
    .bind(&source_currency)
    .bind(&target_currency)
    .bind(amount)
    .bind(fee)
    .bind(fx_rate)
    .bind(target_amount)
    .bind(risk.decision.transfer_status())
    .bind(risk.risk_score)
    .bind(risk.decision.as_str())
    .bind(&counterparty_name)
    .bind(&description)
    .bind(201i32)
    .bind(sqlx::types::Json(&response_json))
    .bind(now)
    .execute(&mut *tx)
    .await;

    if let Err(err) = insert_res {
        let _ = tx.rollback().await;
        if is_unique_violation(&err) {
            return replay_from_db(pool, &redis_conn, &idem_key).await;
        }
        return Err(err.into());
    }

    // Insert balanced multi-leg double-entry ledger entries
    let fee_account_id = fee_revenue_account_id(&source_currency)?;
    if source_currency == target_currency {
        // Domestic: 3 legs
        sqlx::query(
            r#"
            INSERT INTO ledger_entries (transfer_id, account_id, entry_type, leg_type, currency, amount)
            VALUES
                ($1, $2, 'DEBIT',  'PRINCIPAL', $3, $4),
                ($1, $5, 'CREDIT', 'PRINCIPAL', $3, $6),
                ($1, $7, 'CREDIT', 'FEE',       $3, $8)
            "#,
        )
        .bind(transfer_id)
        .bind(from_account.id)
        .bind(&source_currency)
        .bind(total_debit)
        .bind(to_account.id)
        .bind(amount)
        .bind(fee_account_id)
        .bind(fee)
        .execute(&mut *tx)
        .await?;
    } else {
        // Cross-currency FX: 5 legs (3 source currency + 2 target currency)
        let fx_src_account_id = fx_liquidity_account_id(&source_currency)?;
        let fx_tgt_account_id = fx_liquidity_account_id(&target_currency)?;
        sqlx::query(
            r#"
            INSERT INTO ledger_entries (transfer_id, account_id, entry_type, leg_type, currency, amount)
            VALUES
                ($1, $2,  'DEBIT',  'PRINCIPAL', $3, $4),
                ($1, $5,  'CREDIT', 'FX_BRIDGE', $3, $6),
                ($1, $7,  'CREDIT', 'FEE',       $3, $8),
                ($1, $9,  'DEBIT',  'FX_BRIDGE', $10, $11),
                ($1, $12, 'CREDIT', 'PRINCIPAL', $10, $11)
            "#,
        )
        .bind(transfer_id)
        .bind(from_account.id)
        .bind(&source_currency)
        .bind(total_debit)
        .bind(fx_src_account_id)
        .bind(amount)
        .bind(fee_account_id)
        .bind(fee)
        .bind(fx_tgt_account_id)
        .bind(&target_currency)
        .bind(target_amount)
        .bind(to_account.id)
        .execute(&mut *tx)
        .await?;
    }

    // Insert transactional outbox event(s)
    if risk.decision == RiskDecision::Review {
        sqlx::query(
            r#"
            INSERT INTO outbox_events (aggregate_id, topic, event_type, payload)
            VALUES
                ($1, 'payments.settled', 'TRANSFER_SETTLED', $2),
                ($1, 'payments.flagged', 'TRANSFER_FLAGGED', $2)
            "#,
        )
        .bind(transfer_id)
        .bind(sqlx::types::Json(&response_json))
        .execute(&mut *tx)
        .await?;
    } else {
        sqlx::query(
            r#"
            INSERT INTO outbox_events (aggregate_id, topic, event_type, payload)
            VALUES ($1, 'payments.settled', 'TRANSFER_SETTLED', $2)
            "#,
        )
        .bind(transfer_id)
        .bind(sqlx::types::Json(&response_json))
        .execute(&mut *tx)
        .await?;
    }

    tx.commit().await?;

    cache_idempotency(&redis_conn, &idem_key, 201, &response_json).await;
    Ok(build_transfer_response(201, response_json, false))
}

// ============================================================================
// GET /api/v1/accounts/{id}/statement
// ============================================================================

pub async fn get_statement(
    State(state): State<Arc<AppState>>,
    Path(account_id): Path<Uuid>,
    Query(query): Query<StatementQuery>,
) -> Result<Json<StatementResponse>, AppError> {
    let limit = query.limit.unwrap_or(20);
    let offset = query.offset.unwrap_or(0);

    if !(1..=200).contains(&limit) {
        return Err(AppError::bad_request(
            "INVALID_LIMIT",
            "limit must be between 1 and 200",
        ));
    }
    if offset < 0 {
        return Err(AppError::bad_request(
            "INVALID_OFFSET",
            "offset must be >= 0",
        ));
    }

    let pool = state.db()?;

    let account: Option<AccountRow> = sqlx::query_as(
        r#"
        SELECT id, owner_name, iban, currency, balance, risk_tier, created_at
        FROM accounts
        WHERE id = $1 AND account_type = 'CUSTOMER'
        "#,
    )
    .bind(account_id)
    .fetch_optional(pool)
    .await?;

    let account = match account {
        Some(row) => row.into_response(),
        None => {
            return Err(AppError::not_found(
                "ACCOUNT_NOT_FOUND",
                format!("Account {account_id} not found"),
            ))
        }
    };

    let total_entries: i64 =
        sqlx::query_scalar("SELECT COUNT(*) FROM ledger_entries WHERE account_id = $1")
            .bind(account_id)
            .fetch_one(pool)
            .await?;

    let rows: Vec<LedgerEntryRow> = sqlx::query_as(
        r#"
        SELECT id, transfer_id, account_id, entry_type, leg_type, currency, amount, created_at
        FROM ledger_entries
        WHERE account_id = $1
        ORDER BY id DESC
        LIMIT $2 OFFSET $3
        "#,
    )
    .bind(account_id)
    .bind(limit)
    .bind(offset)
    .fetch_all(pool)
    .await?;

    let entries = rows
        .into_iter()
        .map(|row| LedgerEntryItem {
            id: row.id,
            transfer_id: row.transfer_id,
            account_id: row.account_id,
            entry_type: row.entry_type,
            leg_type: row.leg_type,
            currency: row.currency.trim().to_string(),
            amount: format_money(row.amount),
            created_at: row.created_at,
        })
        .collect();

    Ok(Json(StatementResponse {
        account,
        entries,
        total_entries,
        limit,
        offset,
    }))
}

// ============================================================================
// POST /api/v1/reconciliation/run
// ============================================================================

pub async fn run_reconciliation(
    State(state): State<Arc<AppState>>,
    body: Bytes,
) -> Result<Json<ReconciliationResponse>, AppError> {
    let req: ReconciliationRequest = if body.is_empty() {
        ReconciliationRequest::default()
    } else {
        serde_json::from_slice(&body)
            .map_err(|e| AppError::bad_request("INVALID_PAYLOAD", format!("Invalid JSON: {e}")))?
    };

    let max_entries = req.max_entries.unwrap_or(DEFAULT_RECON_MAX_ENTRIES);
    if !(1..=MAX_RECON_ENTRIES).contains(&max_entries) {
        return Err(AppError::bad_request(
            "INVALID_MAX_ENTRIES",
            format!("max_entries must be between 1 and {MAX_RECON_ENTRIES}"),
        ));
    }

    let start = Instant::now();
    let pool = state.db()?;

    // 1. Load all CUSTOMER accounts into memory
    let customer_accounts: Vec<ReconAccountRow> = sqlx::query_as(
        "SELECT id, balance FROM accounts WHERE account_type = 'CUSTOMER'",
    )
    .fetch_all(pool)
    .await?;

    // 2. Load up to max_entries ledger_entries into memory as domain structs
    let entries: Vec<ReconLedgerRow> = sqlx::query_as(
        r#"
        SELECT id, account_id, entry_type, currency, amount
        FROM ledger_entries
        ORDER BY id ASC
        LIMIT $1
        "#,
    )
    .bind(max_entries)
    .fetch_all(pool)
    .await?;

    // 3. Perform per-currency zero-sum and per-customer balance aggregation in Rust memory
    #[derive(Default)]
    struct CurrencyAgg {
        total_debits: Decimal,
        total_credits: Decimal,
        entry_count: usize,
    }

    let mut by_currency: BTreeMap<String, CurrencyAgg> = BTreeMap::new();
    let mut per_account_balance: HashMap<Uuid, Decimal> =
        HashMap::with_capacity(customer_accounts.len());

    for entry in &entries {
        let cur = entry.currency.trim();
        let agg = if let Some(existing) = by_currency.get_mut(cur) {
            existing
        } else {
            by_currency.entry(cur.to_string()).or_default()
        };
        agg.entry_count += 1;

        match entry.entry_type.as_str() {
            "DEBIT" => {
                agg.total_debits += entry.amount;
                *per_account_balance
                    .entry(entry.account_id)
                    .or_insert(Decimal::ZERO) -= entry.amount;
            }
            "CREDIT" => {
                agg.total_credits += entry.amount;
                *per_account_balance
                    .entry(entry.account_id)
                    .or_insert(Decimal::ZERO) += entry.amount;
            }
            _ => {}
        }
    }

    let mut mismatched_accounts = 0usize;
    for acc in &customer_accounts {
        let computed = per_account_balance
            .get(&acc.id)
            .copied()
            .unwrap_or(Decimal::ZERO);
        if round_money(computed) != round_money(acc.balance) {
            mismatched_accounts += 1;
        }
    }

    let mut currencies = Vec::with_capacity(by_currency.len());
    let mut all_currencies_balanced = true;
    for (currency, agg) in by_currency {
        let debits = round_money(agg.total_debits);
        let credits = round_money(agg.total_credits);
        let balanced = debits == credits;
        if !balanced {
            all_currencies_balanced = false;
        }
        currencies.push(CurrencySummary {
            currency,
            total_debits: format_money(debits),
            total_credits: format_money(credits),
            balanced,
            entry_count: agg.entry_count,
        });
    }

    let duration_ms = start.elapsed().as_millis() as u64;

    Ok(Json(ReconciliationResponse {
        entries_processed: entries.len(),
        accounts_checked: customer_accounts.len(),
        all_balanced: all_currencies_balanced && mismatched_accounts == 0,
        mismatched_accounts,
        currencies,
        duration_ms,
    }))
}

// ============================================================================
// Helpers: Redis Idempotency, FX Rate Cache, Velocity Counter, PG 23505 Replay
// ============================================================================

fn build_transfer_response(status: u16, body: serde_json::Value, replayed: bool) -> Response {
    let status_code = StatusCode::from_u16(status).unwrap_or(StatusCode::OK);
    let mut resp = (status_code, Json(body)).into_response();
    let header_val = if replayed {
        HeaderValue::from_static("true")
    } else {
        HeaderValue::from_static("false")
    };
    resp.headers_mut()
        .insert(HEADER_IDEM_REPLAYED.clone(), header_val);
    resp
}

fn is_unique_violation(err: &sqlx::Error) -> bool {
    if let sqlx::Error::Database(db_err) = err {
        return db_err.code().as_deref() == Some("23505");
    }
    false
}

async fn get_cached_idempotency(
    redis_pool: &RedisPool,
    idem_key: &str,
) -> Option<CachedIdempotencyResponse> {
    let mut conn = redis_pool.get();
    let key = format!("idem:{idem_key}");
    match conn.get::<_, Option<String>>(&key).await {
        Ok(Some(raw)) => serde_json::from_str::<CachedIdempotencyResponse>(&raw).ok(),
        Ok(None) => None,
        Err(err) => {
            tracing::warn!(error = %err, key = %key, "Redis GET failed for idempotency key");
            None
        }
    }
}

async fn cache_idempotency(
    redis_pool: &RedisPool,
    idem_key: &str,
    status: u16,
    body: &serde_json::Value,
) {
    let payload = CachedIdempotencyResponse {
        status,
        body: body.clone(),
    };
    if let Ok(serialized) = serde_json::to_string(&payload) {
        let mut conn = redis_pool.get();
        let key = format!("idem:{idem_key}");
        if let Err(err) = conn.set_ex::<_, _, ()>(&key, serialized, IDEM_TTL_SECONDS).await {
            tracing::warn!(error = %err, key = %key, "Redis SETEX failed for idempotency key");
        }
    }
}

async fn fetch_existing_transfer_tx(
    tx: &mut sqlx::Transaction<'_, sqlx::Postgres>,
    idem_key: &str,
) -> Result<Option<StoredTransferReplay>, sqlx::Error> {
    sqlx::query_as(
        "SELECT response_status, response_body FROM transfers WHERE idempotency_key = $1",
    )
    .bind(idem_key)
    .fetch_optional(&mut **tx)
    .await
}

async fn replay_from_db(
    pool: &PgPool,
    redis_pool: &RedisPool,
    idem_key: &str,
) -> Result<Response, AppError> {
    let existing: Option<StoredTransferReplay> = sqlx::query_as(
        "SELECT response_status, response_body FROM transfers WHERE idempotency_key = $1",
    )
    .bind(idem_key)
    .fetch_optional(pool)
    .await?;

    let stored = existing.ok_or_else(|| {
        AppError::internal("Concurrent idempotency conflict occurred but transfer row was not found")
    })?;

    let status_u16 = u16::try_from(stored.response_status).unwrap_or(201);
    let body = stored
        .response_body
        .map(|j| j.0)
        .unwrap_or_else(|| serde_json::json!({}));
    cache_idempotency(redis_pool, idem_key, status_u16, &body).await;
    Ok(build_transfer_response(status_u16, body, true))
}

async fn get_fx_rate(
    pool: &PgPool,
    redis_pool: &RedisPool,
    source_currency: &str,
    target_currency: &str,
) -> Result<Decimal, AppError> {
    let cache_key = format!("fx:{source_currency}:{target_currency}");
    let mut conn = redis_pool.get();

    if let Ok(Some(cached_str)) = conn.get::<_, Option<String>>(&cache_key).await {
        if let Ok(rate) = Decimal::from_str(cached_str.trim()) {
            if rate > Decimal::ZERO {
                return Ok(round_rate(rate));
            }
        }
    }

    let rate: Option<Decimal> = sqlx::query_scalar(
        "SELECT rate FROM fx_rates WHERE source_currency = $1 AND target_currency = $2",
    )
    .bind(source_currency)
    .bind(target_currency)
    .fetch_optional(pool)
    .await?;

    let rate = rate.ok_or_else(|| {
        AppError::bad_request(
            "FX_RATE_NOT_FOUND",
            format!("FX rate not configured for {source_currency} -> {target_currency}"),
        )
    })?;

    let rounded = round_rate(rate);
    if let Err(err) = conn
        .set_ex::<_, _, ()>(&cache_key, format_rate(rounded), FX_TTL_SECONDS)
        .await
    {
        tracing::warn!(error = %err, key = %cache_key, "Redis SETEX failed for FX rate");
    }

    Ok(rounded)
}

async fn increment_velocity(redis_pool: &RedisPool, account_id: Uuid) -> i64 {
    let mut conn = redis_pool.get();
    let key = format!("vel:{account_id}");
    match conn.incr::<_, _, i64>(&key, 1i64).await {
        Ok(count) => {
            if count == 1 {
                if let Err(err) = conn.expire::<_, ()>(&key, VELOCITY_TTL_SECONDS).await {
                    tracing::warn!(error = %err, key = %key, "Redis EXPIRE failed for velocity key");
                }
            }
            count
        }
        Err(err) => {
            tracing::warn!(error = %err, key = %key, "Redis INCR failed for velocity key");
            0
        }
    }
}
