package service

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"strings"
	"time"

	"github.com/fintech-runtime-bench/go-service/internal/domain"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/shopspring/decimal"
)

type AccountService struct {
	pool *pgxpool.Pool
}

func NewAccountService(pool *pgxpool.Pool) *AccountService {
	return &AccountService{pool: pool}
}

func (s *AccountService) CreateAccount(ctx context.Context, req domain.CreateAccountRequest) (*domain.AccountResponse, *AppError) {
	ownerName := strings.TrimSpace(req.OwnerName)
	if ownerName == "" || len(ownerName) > 160 {
		return nil, newAppError(http.StatusBadRequest, "INVALID_OWNER_NAME", "owner_name must be between 1 and 160 characters")
	}

	currency := strings.ToUpper(strings.TrimSpace(req.Currency))
	if !domain.IsValidCurrency(currency) {
		return nil, newAppError(http.StatusBadRequest, "INVALID_CURRENCY", "currency must be one of USD, EUR, GBP, TRY")
	}

	initialBalance, err := domain.ParseMoney(req.InitialBalance)
	if err != nil || initialBalance.IsNegative() {
		return nil, newAppError(http.StatusBadRequest, "INVALID_INITIAL_BALANCE", "initial_balance must be a non-negative decimal string with up to 2 decimal places")
	}

	riskTier := strings.ToUpper(strings.TrimSpace(req.RiskTier))
	if riskTier == "" {
		riskTier = domain.RiskTierStandard
	}
	if !domain.IsValidRiskTier(riskTier) {
		return nil, newAppError(http.StatusBadRequest, "INVALID_RISK_TIER", "risk_tier must be one of STANDARD, HIGH, VIP")
	}

	accountID := uuid.New()
	iban := strings.TrimSpace(req.IBAN)
	if iban == "" {
		iban = domain.GenerateIBAN(currency, accountID)
	} else if len(iban) > 34 {
		return nil, newAppError(http.StatusBadRequest, "INVALID_IBAN", "iban must be at most 34 characters")
	}

	now := time.Now().UTC()
	balStr := initialBalance.StringFixed(2)

	tx, err := s.pool.Begin(ctx)
	if err != nil {
		return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("begin transaction: %v", err))
	}
	defer tx.Rollback(ctx)

	_, err = tx.Exec(ctx, `
		INSERT INTO accounts (id, owner_name, iban, currency, account_type, balance, risk_tier, created_at, updated_at)
		VALUES ($1, $2, $3, $4, 'CUSTOMER', $5::numeric, $6, $7, $7)
	`, accountID.String(), ownerName, iban, currency, balStr, riskTier, now)
	if err != nil {
		var pgErr *pgconn.PgError
		if errors.As(err, &pgErr) && pgErr.Code == "23505" {
			return nil, newAppError(http.StatusBadRequest, "DUPLICATE_IBAN", "an account with this IBAN already exists")
		}
		return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("insert account: %v", err))
	}

	if initialBalance.GreaterThan(domain.DecZero) {
		equityAccountID := domain.EquityFundingAccountID(currency)
		_, err = tx.Exec(ctx, `
			INSERT INTO ledger_entries (transfer_id, account_id, entry_type, leg_type, currency, amount, created_at)
			VALUES
				(NULL, $1, 'DEBIT',  'OPENING', $2, $3::numeric, $4),
				(NULL, $5, 'CREDIT', 'OPENING', $2, $3::numeric, $4)
		`, equityAccountID, currency, balStr, now, accountID.String())
		if err != nil {
			return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("insert opening ledger entries: %v", err))
		}
	}

	if err := tx.Commit(ctx); err != nil {
		return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("commit account transaction: %v", err))
	}

	return &domain.AccountResponse{
		ID:        accountID.String(),
		OwnerName: ownerName,
		IBAN:      iban,
		Currency:  currency,
		Balance:   balStr,
		RiskTier:  riskTier,
		CreatedAt: now,
	}, nil
}

func (s *AccountService) GetStatement(ctx context.Context, accountID string, limit, offset int) (*domain.StatementResponse, *AppError) {
	if _, err := uuid.Parse(accountID); err != nil {
		return nil, newAppError(http.StatusBadRequest, "INVALID_ACCOUNT_ID", "account id must be a valid UUID")
	}

	var (
		acc       domain.AccountResponse
		balText   string
		currency  string
		createdAt time.Time
	)

	err := s.pool.QueryRow(ctx, `
		SELECT id::text, owner_name, iban, currency, balance::text, risk_tier, created_at
		FROM accounts
		WHERE id = $1
	`, accountID).Scan(
		&acc.ID,
		&acc.OwnerName,
		&acc.IBAN,
		&currency,
		&balText,
		&acc.RiskTier,
		&createdAt,
	)
	if err != nil {
		if errors.Is(err, pgx.ErrNoRows) {
			return nil, newAppError(http.StatusNotFound, "ACCOUNT_NOT_FOUND", "account not found")
		}
		return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("query account: %v", err))
	}

	balDec, err := decimal.NewFromString(balText)
	if err != nil {
		return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("parse balance: %v", err))
	}
	acc.Currency = strings.TrimSpace(currency)
	acc.Balance = balDec.StringFixed(2)
	acc.CreatedAt = createdAt.UTC()

	var totalEntries int64
	if err := s.pool.QueryRow(ctx, `
		SELECT COUNT(*) FROM ledger_entries WHERE account_id = $1
	`, accountID).Scan(&totalEntries); err != nil {
		return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("count ledger entries: %v", err))
	}

	rows, err := s.pool.Query(ctx, `
		SELECT id, transfer_id::text, account_id::text, entry_type, leg_type, currency, amount::text, created_at
		FROM ledger_entries
		WHERE account_id = $1
		ORDER BY id DESC
		LIMIT $2 OFFSET $3
	`, accountID, limit, offset)
	if err != nil {
		return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("query ledger entries: %v", err))
	}
	defer rows.Close()

	entries := make([]domain.LedgerEntryItem, 0, limit)
	for rows.Next() {
		var (
			item        domain.LedgerEntryItem
			entryCurr   string
			amountText  string
			entryTime   time.Time
		)
		if err := rows.Scan(
			&item.ID,
			&item.TransferID,
			&item.AccountID,
			&item.EntryType,
			&item.LegType,
			&entryCurr,
			&amountText,
			&entryTime,
		); err != nil {
			return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("scan ledger entry: %v", err))
		}
		amtDec, err := decimal.NewFromString(amountText)
		if err != nil {
			return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("parse ledger amount: %v", err))
		}
		item.Currency = strings.TrimSpace(entryCurr)
		item.Amount = amtDec.StringFixed(2)
		item.CreatedAt = entryTime.UTC()
		entries = append(entries, item)
	}
	if err := rows.Err(); err != nil {
		return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("iterate ledger entries: %v", err))
	}

	return &domain.StatementResponse{
		Account:      acc,
		Entries:      entries,
		TotalEntries: totalEntries,
		Limit:        limit,
		Offset:       offset,
	}, nil
}
