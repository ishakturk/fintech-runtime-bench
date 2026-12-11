package domain

import "time"

type HealthResponse struct {
	Status          string `json:"status"`
	Runtime         string `json:"runtime"`
	SanctionsLoaded int    `json:"sanctions_loaded"`
}

type CreateAccountRequest struct {
	OwnerName      string `json:"owner_name"`
	IBAN           string `json:"iban"`
	Currency       string `json:"currency"`
	InitialBalance string `json:"initial_balance"`
	RiskTier       string `json:"risk_tier"`
}

type AccountResponse struct {
	ID        string    `json:"id"`
	OwnerName string    `json:"owner_name"`
	IBAN      string    `json:"iban"`
	Currency  string    `json:"currency"`
	Balance   string    `json:"balance"`
	RiskTier  string    `json:"risk_tier"`
	CreatedAt time.Time `json:"created_at"`
}

type CreateTransferRequest struct {
	FromAccountID    string `json:"from_account_id"`
	ToAccountID      string `json:"to_account_id"`
	Amount           string `json:"amount"`
	CounterpartyName string `json:"counterparty_name"`
	Description      string `json:"description"`
}

type TransferResponse struct {
	TransferID     string    `json:"transfer_id"`
	IdempotencyKey string    `json:"idempotency_key"`
	FromAccountID  string    `json:"from_account_id"`
	ToAccountID    string    `json:"to_account_id"`
	SourceCurrency string    `json:"source_currency"`
	TargetCurrency string    `json:"target_currency"`
	Amount         string    `json:"amount"`
	Fee            string    `json:"fee"`
	FXRate         string    `json:"fx_rate"`
	TargetAmount   string    `json:"target_amount"`
	Status         string    `json:"status"`
	RiskScore      int       `json:"risk_score"`
	RiskDecision   string    `json:"risk_decision"`
	Reason         string    `json:"reason,omitempty"`
	CreatedAt      time.Time `json:"created_at"`
}

type LedgerEntryItem struct {
	ID         int64     `json:"id"`
	TransferID *string   `json:"transfer_id"`
	AccountID  string    `json:"account_id"`
	EntryType  string    `json:"entry_type"`
	LegType    string    `json:"leg_type"`
	Currency   string    `json:"currency"`
	Amount     string    `json:"amount"`
	CreatedAt  time.Time `json:"created_at"`
}

type StatementResponse struct {
	Account      AccountResponse   `json:"account"`
	Entries      []LedgerEntryItem `json:"entries"`
	TotalEntries int64             `json:"total_entries"`
	Limit        int               `json:"limit"`
	Offset       int               `json:"offset"`
}

type ReconciliationRequest struct {
	MaxEntries *int `json:"max_entries"`
}

type CurrencySummary struct {
	Currency     string `json:"currency"`
	TotalDebits  string `json:"total_debits"`
	TotalCredits string `json:"total_credits"`
	Balanced     bool   `json:"balanced"`
	EntryCount   int64  `json:"entry_count"`
}

type ReconciliationResponse struct {
	EntriesProcessed   int               `json:"entries_processed"`
	AccountsChecked    int               `json:"accounts_checked"`
	AllBalanced        bool              `json:"all_balanced"`
	MismatchedAccounts int               `json:"mismatched_accounts"`
	Currencies         []CurrencySummary `json:"currencies"`
	DurationMs         int64             `json:"duration_ms"`
}

type ErrorResponse struct {
	Code    string `json:"code"`
	Message string `json:"message"`
}
