-- FinTech Runtime Bench: Core Double-Entry Ledger & Outbox Schema
-- Shared identically across Java 8, Java 21, Java 25, Go, and Rust services.

CREATE EXTENSION IF NOT EXISTS "pgcrypto";

CREATE TABLE IF NOT EXISTS accounts (
    id              UUID PRIMARY KEY,
    owner_name      VARCHAR(160) NOT NULL,
    iban            VARCHAR(34) NOT NULL UNIQUE,
    currency        CHAR(3) NOT NULL CHECK (currency IN ('USD', 'EUR', 'GBP', 'TRY')),
    account_type    VARCHAR(20) NOT NULL DEFAULT 'CUSTOMER'
                    CHECK (account_type IN ('CUSTOMER', 'FEE_REVENUE', 'FX_LIQUIDITY', 'EQUITY_FUNDING')),
    balance         NUMERIC(19, 2) NOT NULL DEFAULT 0.00,
    risk_tier       VARCHAR(16) NOT NULL DEFAULT 'STANDARD'
                    CHECK (risk_tier IN ('STANDARD', 'HIGH', 'VIP')),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_accounts_type_currency ON accounts (account_type, currency);

CREATE TABLE IF NOT EXISTS fx_rates (
    source_currency CHAR(3) NOT NULL CHECK (source_currency IN ('USD', 'EUR', 'GBP', 'TRY')),
    target_currency CHAR(3) NOT NULL CHECK (target_currency IN ('USD', 'EUR', 'GBP', 'TRY')),
    rate            NUMERIC(12, 6) NOT NULL CHECK (rate > 0),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (source_currency, target_currency)
);

CREATE TABLE IF NOT EXISTS transfers (
    id                UUID PRIMARY KEY,
    idempotency_key   VARCHAR(128) NOT NULL UNIQUE,
    from_account_id   UUID NOT NULL REFERENCES accounts(id),
    to_account_id     UUID NOT NULL REFERENCES accounts(id),
    source_currency   CHAR(3) NOT NULL,
    target_currency   CHAR(3) NOT NULL,
    amount            NUMERIC(19, 2) NOT NULL CHECK (amount > 0),
    fee               NUMERIC(19, 2) NOT NULL CHECK (fee >= 0),
    fx_rate           NUMERIC(12, 6) NOT NULL CHECK (fx_rate > 0),
    target_amount     NUMERIC(19, 2) NOT NULL CHECK (target_amount > 0),
    status            VARCHAR(24) NOT NULL
                      CHECK (status IN ('SETTLED', 'FLAGGED_SETTLED', 'BLOCKED')),
    risk_score        INT NOT NULL CHECK (risk_score >= 0 AND risk_score <= 100),
    risk_decision     VARCHAR(16) NOT NULL
                      CHECK (risk_decision IN ('APPROVE', 'REVIEW', 'BLOCK')),
    counterparty_name VARCHAR(160),
    description       VARCHAR(255),
    response_status   INT NOT NULL DEFAULT 201,
    response_body     JSONB,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_transfers_from_created ON transfers (from_account_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_transfers_to_created ON transfers (to_account_id, created_at DESC);

CREATE TABLE IF NOT EXISTS ledger_entries (
    id              BIGSERIAL PRIMARY KEY,
    transfer_id     UUID REFERENCES transfers(id),
    account_id      UUID NOT NULL REFERENCES accounts(id),
    entry_type      VARCHAR(10) NOT NULL CHECK (entry_type IN ('DEBIT', 'CREDIT')),
    leg_type        VARCHAR(20) NOT NULL DEFAULT 'PRINCIPAL'
                    CHECK (leg_type IN ('OPENING', 'PRINCIPAL', 'FEE', 'FX_BRIDGE')),
    currency        CHAR(3) NOT NULL CHECK (currency IN ('USD', 'EUR', 'GBP', 'TRY')),
    amount          NUMERIC(19, 2) NOT NULL CHECK (amount > 0),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_ledger_account_created ON ledger_entries (account_id, id DESC);
CREATE INDEX IF NOT EXISTS idx_ledger_transfer ON ledger_entries (transfer_id);
CREATE INDEX IF NOT EXISTS idx_ledger_currency ON ledger_entries (currency);

CREATE TABLE IF NOT EXISTS outbox_events (
    id              BIGSERIAL PRIMARY KEY,
    aggregate_id    UUID NOT NULL,
    topic           VARCHAR(64) NOT NULL,
    event_type      VARCHAR(64) NOT NULL,
    payload         JSONB NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    published_at    TIMESTAMPTZ
);

CREATE INDEX IF NOT EXISTS idx_outbox_unpublished ON outbox_events (id) WHERE published_at IS NULL;

-- ============================================================================
-- Deterministic System Accounts (FEE_REVENUE, FX_LIQUIDITY, EQUITY_FUNDING)
-- ============================================================================
INSERT INTO accounts (id, owner_name, iban, currency, account_type, balance) VALUES
    ('00000000-0000-0000-0000-000000000001', 'SYSTEM_FEE_USD',    'SYSFEEUSD000000000001', 'USD', 'FEE_REVENUE',    0.00),
    ('00000000-0000-0000-0000-000000000002', 'SYSTEM_FEE_EUR',    'SYSFEEEUR000000000002', 'EUR', 'FEE_REVENUE',    0.00),
    ('00000000-0000-0000-0000-000000000003', 'SYSTEM_FEE_GBP',    'SYSFEEGBP000000000003', 'GBP', 'FEE_REVENUE',    0.00),
    ('00000000-0000-0000-0000-000000000004', 'SYSTEM_FEE_TRY',    'SYSFEETRY000000000004', 'TRY', 'FEE_REVENUE',    0.00),
    ('00000000-0000-0000-0000-000000000011', 'SYSTEM_FX_USD',     'SYSFXUSD0000000000011', 'USD', 'FX_LIQUIDITY',   0.00),
    ('00000000-0000-0000-0000-000000000012', 'SYSTEM_FX_EUR',     'SYSFXEUR0000000000012', 'EUR', 'FX_LIQUIDITY',   0.00),
    ('00000000-0000-0000-0000-000000000013', 'SYSTEM_FX_GBP',     'SYSFXGBP0000000000013', 'GBP', 'FX_LIQUIDITY',   0.00),
    ('00000000-0000-0000-0000-000000000014', 'SYSTEM_FX_TRY',     'SYSFXTRY0000000000014', 'TRY', 'FX_LIQUIDITY',   0.00),
    ('00000000-0000-0000-0000-000000000021', 'SYSTEM_EQUITY_USD', 'SYSEQUSD0000000000021', 'USD', 'EQUITY_FUNDING', 0.00),
    ('00000000-0000-0000-0000-000000000022', 'SYSTEM_EQUITY_EUR', 'SYSEQEUR0000000000022', 'EUR', 'EQUITY_FUNDING', 0.00),
    ('00000000-0000-0000-0000-000000000023', 'SYSTEM_EQUITY_GBP', 'SYSEQGBP0000000000023', 'GBP', 'EQUITY_FUNDING', 0.00),
    ('00000000-0000-0000-0000-000000000024', 'SYSTEM_EQUITY_TRY', 'SYSEQTRY0000000000024', 'TRY', 'EQUITY_FUNDING', 0.00)
ON CONFLICT (id) DO NOTHING;

-- ============================================================================
-- Deterministic FX Rates Seed (Exact 6-decimal rates)
-- ============================================================================
INSERT INTO fx_rates (source_currency, target_currency, rate) VALUES
    ('USD', 'USD', 1.000000),
    ('EUR', 'EUR', 1.000000),
    ('GBP', 'GBP', 1.000000),
    ('TRY', 'TRY', 1.000000),
    ('USD', 'EUR', 0.920000),
    ('EUR', 'USD', 1.086957),
    ('USD', 'GBP', 0.790000),
    ('GBP', 'USD', 1.265823),
    ('USD', 'TRY', 34.500000),
    ('TRY', 'USD', 0.028986),
    ('EUR', 'GBP', 0.858696),
    ('GBP', 'EUR', 1.164557),
    ('EUR', 'TRY', 37.500000),
    ('TRY', 'EUR', 0.026667),
    ('GBP', 'TRY', 43.670886),
    ('TRY', 'GBP', 0.022899)
ON CONFLICT (source_currency, target_currency) DO UPDATE SET rate = EXCLUDED.rate;
