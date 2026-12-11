package service

import (
	"context"
	"fmt"
	"net/http"
	"sort"
	"strings"
	"time"

	"github.com/fintech-runtime-bench/go-service/internal/domain"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/shopspring/decimal"
)

type customerAccountRecord struct {
	ID       string
	Currency string
	Balance  decimal.Decimal
}

type ledgerEntryRecord struct {
	ID        int64
	AccountID string
	EntryType string
	Currency  string
	Amount    decimal.Decimal
}

type currencyAccumulator struct {
	totalDebits  decimal.Decimal
	totalCredits decimal.Decimal
	entryCount   int64
}

type ReconciliationService struct {
	pool *pgxpool.Pool
}

func NewReconciliationService(pool *pgxpool.Pool) *ReconciliationService {
	return &ReconciliationService{pool: pool}
}

// RunReconciliation performs End-of-Day double-entry reconciliation strictly in Go application memory.
func (s *ReconciliationService) RunReconciliation(ctx context.Context, maxEntries int) (*domain.ReconciliationResponse, *AppError) {
	start := time.Now()

	// 1. Load all CUSTOMER accounts into application memory.
	accRows, err := s.pool.Query(ctx, `
		SELECT id::text, currency, balance::text
		FROM accounts
		WHERE account_type = 'CUSTOMER'
	`)
	if err != nil {
		return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("query customer accounts: %v", err))
	}

	customerAccounts := make([]customerAccountRecord, 0, 1024)
	customerIndex := make(map[string]int, 1024)
	for accRows.Next() {
		var (
			id      string
			curr    string
			balText string
		)
		if err := accRows.Scan(&id, &curr, &balText); err != nil {
			accRows.Close()
			return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("scan customer account: %v", err))
		}
		bal, err := decimal.NewFromString(balText)
		if err != nil {
			accRows.Close()
			return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("parse customer balance: %v", err))
		}
		customerIndex[id] = len(customerAccounts)
		customerAccounts = append(customerAccounts, customerAccountRecord{
			ID:       id,
			Currency: strings.TrimSpace(curr),
			Balance:  bal,
		})
	}
	accRows.Close()
	if err := accRows.Err(); err != nil {
		return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("iterate customer accounts: %v", err))
	}

	// 2. Load up to maxEntries ledger entries into domain structs in application memory.
	entryRows, err := s.pool.Query(ctx, `
		SELECT id, account_id::text, entry_type, currency, amount::text
		FROM ledger_entries
		ORDER BY id ASC
		LIMIT $1
	`, maxEntries)
	if err != nil {
		return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("query ledger entries: %v", err))
	}

	entries := make([]ledgerEntryRecord, 0, min(maxEntries, 16384))
	for entryRows.Next() {
		var (
			rec        ledgerEntryRecord
			curr       string
			amountText string
		)
		if err := entryRows.Scan(&rec.ID, &rec.AccountID, &rec.EntryType, &curr, &amountText); err != nil {
			entryRows.Close()
			return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("scan ledger entry: %v", err))
		}
		amt, err := decimal.NewFromString(amountText)
		if err != nil {
			entryRows.Close()
			return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("parse ledger amount: %v", err))
		}
		rec.Currency = strings.TrimSpace(curr)
		rec.Amount = amt
		entries = append(entries, rec)
	}
	entryRows.Close()
	if err := entryRows.Err(); err != nil {
		return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("iterate ledger entries: %v", err))
	}

	// 3. Aggregate per-currency totals and per-customer computed balances in Go memory.
	currencyTotals := make(map[string]*currencyAccumulator, 4)
	computedBalances := make([]decimal.Decimal, len(customerAccounts))

	for i := range entries {
		e := &entries[i]

		acc, ok := currencyTotals[e.Currency]
		if !ok {
			acc = &currencyAccumulator{}
			currencyTotals[e.Currency] = acc
		}
		acc.entryCount++

		if e.EntryType == domain.EntryTypeDebit {
			acc.totalDebits = acc.totalDebits.Add(e.Amount)
			if idx, isCustomer := customerIndex[e.AccountID]; isCustomer {
				computedBalances[idx] = computedBalances[idx].Sub(e.Amount)
			}
		} else if e.EntryType == domain.EntryTypeCredit {
			acc.totalCredits = acc.totalCredits.Add(e.Amount)
			if idx, isCustomer := customerIndex[e.AccountID]; isCustomer {
				computedBalances[idx] = computedBalances[idx].Add(e.Amount)
			}
		}
	}

	// 4. Verify zero-sum per currency and stored vs computed balance per customer account.
	mismatchedAccounts := 0
	for i := range customerAccounts {
		if !computedBalances[i].Equal(customerAccounts[i].Balance) {
			mismatchedAccounts++
		}
	}

	currencyKeys := make([]string, 0, len(currencyTotals))
	for k := range currencyTotals {
		currencyKeys = append(currencyKeys, k)
	}
	sort.Strings(currencyKeys)

	summaries := make([]domain.CurrencySummary, 0, len(currencyKeys))
	allCurrenciesBalanced := true
	for _, curr := range currencyKeys {
		acc := currencyTotals[curr]
		balanced := acc.totalDebits.Equal(acc.totalCredits)
		if !balanced {
			allCurrenciesBalanced = false
		}
		summaries = append(summaries, domain.CurrencySummary{
			Currency:     curr,
			TotalDebits:  acc.totalDebits.StringFixed(2),
			TotalCredits: acc.totalCredits.StringFixed(2),
			Balanced:     balanced,
			EntryCount:   acc.entryCount,
		})
	}

	allBalanced := allCurrenciesBalanced && mismatchedAccounts == 0

	return &domain.ReconciliationResponse{
		EntriesProcessed:   len(entries),
		AccountsChecked:    len(customerAccounts),
		AllBalanced:        allBalanced,
		MismatchedAccounts: mismatchedAccounts,
		Currencies:         summaries,
		DurationMs:         time.Since(start).Milliseconds(),
	}, nil
}
