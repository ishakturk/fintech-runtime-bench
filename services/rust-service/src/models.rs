use std::str::FromStr;

use chrono::{DateTime, Utc};
use rust_decimal::{Decimal, RoundingStrategy};
use serde::{Deserialize, Serialize};
use uuid::Uuid;

use crate::error::AppError;

pub const SUPPORTED_CURRENCIES: [&str; 4] = ["USD", "EUR", "GBP", "TRY"];
pub const SUPPORTED_RISK_TIERS: [&str; 3] = ["STANDARD", "HIGH", "VIP"];

// Deterministic system account UUIDs seeded in spec/migrations/001_init.sql
const FEE_USD: Uuid = Uuid::from_u128(0x00000000_0000_0000_0000_000000000001);
const FEE_EUR: Uuid = Uuid::from_u128(0x00000000_0000_0000_0000_000000000002);
const FEE_GBP: Uuid = Uuid::from_u128(0x00000000_0000_0000_0000_000000000003);
const FEE_TRY: Uuid = Uuid::from_u128(0x00000000_0000_0000_0000_000000000004);

const FX_USD: Uuid = Uuid::from_u128(0x00000000_0000_0000_0000_000000000011);
const FX_EUR: Uuid = Uuid::from_u128(0x00000000_0000_0000_0000_000000000012);
const FX_GBP: Uuid = Uuid::from_u128(0x00000000_0000_0000_0000_000000000013);
const FX_TRY: Uuid = Uuid::from_u128(0x00000000_0000_0000_0000_000000000014);

const EQ_USD: Uuid = Uuid::from_u128(0x00000000_0000_0000_0000_000000000021);
const EQ_EUR: Uuid = Uuid::from_u128(0x00000000_0000_0000_0000_000000000022);
const EQ_GBP: Uuid = Uuid::from_u128(0x00000000_0000_0000_0000_000000000023);
const EQ_TRY: Uuid = Uuid::from_u128(0x00000000_0000_0000_0000_000000000024);

pub fn fee_revenue_account_id(currency: &str) -> Result<Uuid, AppError> {
    match currency {
        "USD" => Ok(FEE_USD),
        "EUR" => Ok(FEE_EUR),
        "GBP" => Ok(FEE_GBP),
        "TRY" => Ok(FEE_TRY),
        _ => Err(AppError::bad_request(
            "UNSUPPORTED_CURRENCY",
            format!("Unsupported currency: {currency}"),
        )),
    }
}

pub fn fx_liquidity_account_id(currency: &str) -> Result<Uuid, AppError> {
    match currency {
        "USD" => Ok(FX_USD),
        "EUR" => Ok(FX_EUR),
        "GBP" => Ok(FX_GBP),
        "TRY" => Ok(FX_TRY),
        _ => Err(AppError::bad_request(
            "UNSUPPORTED_CURRENCY",
            format!("Unsupported currency: {currency}"),
        )),
    }
}

pub fn equity_funding_account_id(currency: &str) -> Result<Uuid, AppError> {
    match currency {
        "USD" => Ok(EQ_USD),
        "EUR" => Ok(EQ_EUR),
        "GBP" => Ok(EQ_GBP),
        "TRY" => Ok(EQ_TRY),
        _ => Err(AppError::bad_request(
            "UNSUPPORTED_CURRENCY",
            format!("Unsupported currency: {currency}"),
        )),
    }
}

pub fn validate_currency(raw: &str) -> Result<String, AppError> {
    let trimmed = raw.trim().to_uppercase();
    if SUPPORTED_CURRENCIES.contains(&trimmed.as_str()) {
        Ok(trimmed)
    } else {
        Err(AppError::bad_request(
            "INVALID_CURRENCY",
            format!("Currency must be one of USD, EUR, GBP, TRY; got '{raw}'"),
        ))
    }
}

pub fn validate_risk_tier(raw: Option<String>) -> Result<String, AppError> {
    let tier = match raw {
        Some(v) if !v.trim().is_empty() => v.trim().to_uppercase(),
        _ => return Ok("STANDARD".to_string()),
    };
    if SUPPORTED_RISK_TIERS.contains(&tier.as_str()) {
        Ok(tier)
    } else {
        Err(AppError::bad_request(
            "INVALID_RISK_TIER",
            format!("risk_tier must be one of STANDARD, HIGH, VIP; got '{tier}'"),
        ))
    }
}

pub fn generate_iban(currency: &str, account_id: Uuid) -> String {
    let country = match currency {
        "USD" => "US",
        "EUR" => "DE",
        "GBP" => "GB",
        "TRY" => "TR",
        _ => "US",
    };
    let hex = account_id.simple().to_string().to_uppercase();
    format!("{country}00{}", &hex[..20])
}

pub fn round_money(val: Decimal) -> Decimal {
    val.round_dp_with_strategy(2, RoundingStrategy::MidpointNearestEven)
}

pub fn round_rate(val: Decimal) -> Decimal {
    val.round_dp_with_strategy(6, RoundingStrategy::MidpointNearestEven)
}

pub fn format_money(val: Decimal) -> String {
    format!("{:.2}", round_money(val))
}

pub fn format_rate(val: Decimal) -> String {
    format!("{:.6}", round_rate(val))
}

/// Validates and parses decimal strings matching `^\d+(\.\d{1,2})?$`.
pub fn parse_money_str(raw: &str, allow_zero: bool) -> Result<Decimal, AppError> {
    let s = raw.trim();
    if s.is_empty() {
        return Err(AppError::bad_request(
            "INVALID_AMOUNT",
            "Monetary amount cannot be empty",
        ));
    }

    let mut parts = s.split('.');
    let int_part = parts.next().unwrap_or("");
    let frac_part = parts.next();
    if parts.next().is_some() {
        return Err(AppError::bad_request(
            "INVALID_AMOUNT",
            format!("Invalid monetary format: '{raw}'"),
        ));
    }

    if int_part.is_empty() || !int_part.bytes().all(|b| b.is_ascii_digit()) {
        return Err(AppError::bad_request(
            "INVALID_AMOUNT",
            format!("Invalid monetary format: '{raw}'"),
        ));
    }

    if let Some(frac) = frac_part {
        if frac.is_empty() || frac.len() > 2 || !frac.bytes().all(|b| b.is_ascii_digit()) {
            return Err(AppError::bad_request(
                "INVALID_AMOUNT",
                format!("Amount must have at most 2 decimal places: '{raw}'"),
            ));
        }
    }

    let dec = Decimal::from_str(s).map_err(|_| {
        AppError::bad_request("INVALID_AMOUNT", format!("Cannot parse amount: '{raw}'"))
    })?;

    if allow_zero {
        if dec < Decimal::ZERO {
            return Err(AppError::bad_request(
                "INVALID_AMOUNT",
                "Amount must be non-negative",
            ));
        }
    } else if dec <= Decimal::ZERO {
        return Err(AppError::bad_request(
            "INVALID_AMOUNT",
            "Amount must be greater than zero",
        ));
    }

    Ok(round_money(dec))
}

// ============================================================================
// HTTP Request & Response DTOs
// ============================================================================

#[derive(Debug, Serialize)]
pub struct HealthResponse {
    pub status: &'static str,
    pub runtime: String,
    pub sanctions_loaded: usize,
}

#[derive(Debug, Serialize)]
pub struct ErrorResponse {
    pub code: String,
    pub message: String,
}

#[derive(Debug, Deserialize)]
pub struct CreateAccountRequest {
    pub owner_name: String,
    pub iban: Option<String>,
    pub currency: String,
    pub initial_balance: String,
    pub risk_tier: Option<String>,
}

#[derive(Debug, Serialize, Deserialize, Clone)]
pub struct AccountResponse {
    pub id: Uuid,
    pub owner_name: String,
    pub iban: String,
    pub currency: String,
    pub balance: String,
    pub risk_tier: String,
    pub created_at: DateTime<Utc>,
}

#[derive(Debug, Deserialize)]
pub struct CreateTransferRequest {
    pub from_account_id: Uuid,
    pub to_account_id: Uuid,
    pub amount: String,
    pub counterparty_name: Option<String>,
    pub description: Option<String>,
}

#[derive(Debug, Serialize, Deserialize, Clone)]
pub struct TransferResponse {
    pub transfer_id: Uuid,
    pub idempotency_key: String,
    pub from_account_id: Uuid,
    pub to_account_id: Uuid,
    pub source_currency: String,
    pub target_currency: String,
    pub amount: String,
    pub fee: String,
    pub fx_rate: String,
    pub target_amount: String,
    pub status: String,
    pub risk_score: i32,
    pub risk_decision: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub reason: Option<String>,
    pub created_at: DateTime<Utc>,
}

#[derive(Debug, Serialize)]
pub struct LedgerEntryItem {
    pub id: i64,
    pub transfer_id: Option<Uuid>,
    pub account_id: Uuid,
    pub entry_type: String,
    pub leg_type: String,
    pub currency: String,
    pub amount: String,
    pub created_at: DateTime<Utc>,
}

#[derive(Debug, Serialize)]
pub struct StatementResponse {
    pub account: AccountResponse,
    pub entries: Vec<LedgerEntryItem>,
    pub total_entries: i64,
    pub limit: i64,
    pub offset: i64,
}

#[derive(Debug, Deserialize, Default)]
pub struct ReconciliationRequest {
    pub max_entries: Option<i64>,
}

#[derive(Debug, Serialize)]
pub struct CurrencySummary {
    pub currency: String,
    pub total_debits: String,
    pub total_credits: String,
    pub balanced: bool,
    pub entry_count: usize,
}

#[derive(Debug, Serialize)]
pub struct ReconciliationResponse {
    pub entries_processed: usize,
    pub accounts_checked: usize,
    pub all_balanced: bool,
    pub mismatched_accounts: usize,
    pub currencies: Vec<CurrencySummary>,
    pub duration_ms: u64,
}

#[derive(Debug, Serialize, Deserialize)]
pub struct CachedIdempotencyResponse {
    pub status: u16,
    pub body: serde_json::Value,
}

#[cfg(test)]
mod tests {
    use super::*;
    use rust_decimal_macros::dec;

    #[test]
    fn test_system_account_uuids() {
        assert_eq!(
            fee_revenue_account_id("USD").unwrap().to_string(),
            "00000000-0000-0000-0000-000000000001"
        );
        assert_eq!(
            fee_revenue_account_id("TRY").unwrap().to_string(),
            "00000000-0000-0000-0000-000000000004"
        );
        assert_eq!(
            fx_liquidity_account_id("EUR").unwrap().to_string(),
            "00000000-0000-0000-0000-000000000012"
        );
        assert_eq!(
            equity_funding_account_id("GBP").unwrap().to_string(),
            "00000000-0000-0000-0000-000000000023"
        );
    }

    #[test]
    fn test_parse_money_str() {
        assert_eq!(parse_money_str("1000.00", false).unwrap(), dec!(1000.00));
        assert_eq!(parse_money_str("0.00", true).unwrap(), dec!(0.00));
        assert!(parse_money_str("0.00", false).is_err());
        assert!(parse_money_str("-10.00", true).is_err());
        assert!(parse_money_str("10.123", false).is_err());
        assert!(parse_money_str("abc", false).is_err());
        assert_eq!(format_money(dec!(12.5)), "12.50");
        assert_eq!(format_rate(dec!(0.92)), "0.920000");
    }
}
