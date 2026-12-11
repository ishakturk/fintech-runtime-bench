package service

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"strings"
	"time"

	"github.com/fintech-runtime-bench/go-service/internal/domain"
	"github.com/fintech-runtime-bench/go-service/internal/sanctions"
	"github.com/fintech-runtime-bench/go-service/internal/store"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/shopspring/decimal"
)

type TransferResult struct {
	StatusCode int
	Body       []byte
	Replayed   bool
}

type lockedAccount struct {
	ID        string
	OwnerName string
	IBAN      string
	Currency  string
	Balance   decimal.Decimal
}

type TransferService struct {
	pool          *pgxpool.Pool
	redis         *store.RedisStore
	watchlist     *sanctions.Watchlist
	velocityLimit int64
}

func NewTransferService(
	pool *pgxpool.Pool,
	redisStore *store.RedisStore,
	watchlist *sanctions.Watchlist,
	velocityLimit int64,
) *TransferService {
	return &TransferService{
		pool:          pool,
		redis:         redisStore,
		watchlist:     watchlist,
		velocityLimit: velocityLimit,
	}
}

func (s *TransferService) ExecuteTransfer(
	ctx context.Context,
	idempotencyKey string,
	req domain.CreateTransferRequest,
) (*TransferResult, *AppError) {
	idemKey := strings.TrimSpace(idempotencyKey)
	if idemKey == "" || len(idemKey) > 128 {
		return nil, newAppError(http.StatusBadRequest, "MISSING_IDEMPOTENCY_KEY", "Idempotency-Key header is required and must be at most 128 characters")
	}

	fromUUID, err := uuid.Parse(strings.TrimSpace(req.FromAccountID))
	if err != nil {
		return nil, newAppError(http.StatusBadRequest, "INVALID_FROM_ACCOUNT", "from_account_id must be a valid UUID")
	}
	toUUID, err := uuid.Parse(strings.TrimSpace(req.ToAccountID))
	if err != nil {
		return nil, newAppError(http.StatusBadRequest, "INVALID_TO_ACCOUNT", "to_account_id must be a valid UUID")
	}
	if fromUUID == toUUID {
		return nil, newAppError(http.StatusBadRequest, "SELF_TRANSFER_NOT_ALLOWED", "from_account_id and to_account_id must be different")
	}

	amount, err := domain.ParseMoney(req.Amount)
	if err != nil || !amount.GreaterThan(domain.DecZero) {
		return nil, newAppError(http.StatusBadRequest, "INVALID_AMOUNT", "amount must be a positive decimal string with up to 2 decimal places")
	}

	counterpartyName := strings.TrimSpace(req.CounterpartyName)
	if len(counterpartyName) > 160 {
		return nil, newAppError(http.StatusBadRequest, "INVALID_COUNTERPARTY_NAME", "counterparty_name must be at most 160 characters")
	}
	description := strings.TrimSpace(req.Description)
	if len(description) > 255 {
		return nil, newAppError(http.StatusBadRequest, "INVALID_DESCRIPTION", "description must be at most 255 characters")
	}

	// Fast path: check Redis idempotency cache before touching PostgreSQL.
	if cached, hit, err := s.redis.GetIdempotency(ctx, idemKey); err == nil && hit {
		return &TransferResult{
			StatusCode: cached.Status,
			Body:       []byte(cached.Body),
			Replayed:   true,
		}, nil
	} else if err != nil {
		slog.Warn("redis idempotency lookup failed, falling back to db", "err", err)
	}

	fromIDStr := fromUUID.String()
	toIDStr := toUUID.String()

	tx, err := s.pool.Begin(ctx)
	if err != nil {
		return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("begin transaction: %v", err))
	}
	defer tx.Rollback(ctx)

	// Deadlock-free sorted UUID row locking of ONLY the two customer accounts.
	rows, err := tx.Query(ctx, `
		SELECT id::text, owner_name, iban, currency, balance::text
		FROM accounts
		WHERE id IN ($1, $2) AND account_type = 'CUSTOMER'
		ORDER BY id ASC
		FOR UPDATE
	`, fromIDStr, toIDStr)
	if err != nil {
		return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("lock accounts: %v", err))
	}

	var fromAcc, toAcc *lockedAccount
	for rows.Next() {
		var (
			acc     lockedAccount
			curr    string
			balText string
		)
		if err := rows.Scan(&acc.ID, &acc.OwnerName, &acc.IBAN, &curr, &balText); err != nil {
			rows.Close()
			return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("scan locked account: %v", err))
		}
		balDec, err := decimal.NewFromString(balText)
		if err != nil {
			rows.Close()
			return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("parse account balance: %v", err))
		}
		acc.Currency = strings.TrimSpace(curr)
		acc.Balance = balDec

		accCopy := acc
		if acc.ID == fromIDStr {
			fromAcc = &accCopy
		} else if acc.ID == toIDStr {
			toAcc = &accCopy
		}
	}
	rows.Close()
	if err := rows.Err(); err != nil {
		return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("iterate locked accounts: %v", err))
	}

	if fromAcc == nil || toAcc == nil {
		return nil, newAppError(http.StatusNotFound, "ACCOUNT_NOT_FOUND", "source or destination customer account not found")
	}

	// Re-check persisted idempotency record after acquiring row locks so concurrent
	// duplicate requests replay immediately without mutating velocity or balances.
	var (
		existingStatus int
		existingBody   []byte
	)
	err = tx.QueryRow(ctx, `
		SELECT response_status, response_body
		FROM transfers
		WHERE idempotency_key = $1
	`, idemKey).Scan(&existingStatus, &existingBody)
	if err == nil {
		_ = tx.Rollback(ctx)
		_ = s.redis.SetIdempotency(ctx, idemKey, existingStatus, existingBody)
		return &TransferResult{
			StatusCode: existingStatus,
			Body:       existingBody,
			Replayed:   true,
		}, nil
	} else if !errors.Is(err, pgx.ErrNoRows) {
		return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("check idempotency: %v", err))
	}

	// Compute FX rate, tiered fee, and target amount using exact decimal arithmetic.
	fxRate, appErr := s.resolveFXRate(ctx, tx, fromAcc.Currency, toAcc.Currency)
	if appErr != nil {
		return nil, appErr
	}
	fee := domain.CalculateFee(amount, fromAcc.Currency, toAcc.Currency)
	targetAmount := domain.CalculateTargetAmount(amount, fxRate)
	if !targetAmount.GreaterThan(domain.DecZero) {
		return nil, newAppError(http.StatusBadRequest, "INVALID_AMOUNT", "converted target amount must be greater than 0.00")
	}

	// Inline sanctions screening & real-time risk scoring.
	sanctionsWeight := s.watchlist.ScreenNamesAndIBANs(
		[]string{fromAcc.OwnerName, toAcc.OwnerName, counterpartyName},
		[]string{fromAcc.IBAN, toAcc.IBAN},
	)

	velocityCount, err := s.redis.IncrementVelocity(ctx, fromAcc.ID)
	if err != nil {
		slog.Warn("redis velocity increment failed, continuing with 0", "account_id", fromAcc.ID, "err", err)
		velocityCount = 0
	}

	riskScore, riskDecision, transferStatus, reason := domain.EvaluateRisk(
		sanctionsWeight,
		velocityCount,
		s.velocityLimit,
		amount,
		fromAcc.Currency,
		toAcc.Currency,
	)

	transferID := uuid.New()
	now := time.Now().UTC()

	resp := domain.TransferResponse{
		TransferID:     transferID.String(),
		IdempotencyKey: idemKey,
		FromAccountID:  fromAcc.ID,
		ToAccountID:    toAcc.ID,
		SourceCurrency: fromAcc.Currency,
		TargetCurrency: toAcc.Currency,
		Amount:         amount.StringFixed(2),
		Fee:            fee.StringFixed(2),
		FXRate:         fxRate.StringFixed(6),
		TargetAmount:   targetAmount.StringFixed(2),
		Status:         transferStatus,
		RiskScore:      riskScore,
		RiskDecision:   riskDecision,
		Reason:         reason,
		CreatedAt:      now,
	}

	// BLOCK path: persist BLOCKED transfer + payments.flagged outbox event, no balance or ledger changes.
	if riskDecision == domain.RiskDecisionBlock {
		respBytes, err := json.Marshal(resp)
		if err != nil {
			return nil, newAppError(http.StatusInternalServerError, "SERIALIZATION_ERROR", fmt.Sprintf("marshal response: %v", err))
		}

		_, err = tx.Exec(ctx, `
			INSERT INTO transfers (
				id, idempotency_key, from_account_id, to_account_id,
				source_currency, target_currency, amount, fee, fx_rate, target_amount,
				status, risk_score, risk_decision, counterparty_name, description,
				response_status, response_body, created_at
			) VALUES (
				$1, $2, $3, $4,
				$5, $6, $7::numeric, $8::numeric, $9::numeric, $10::numeric,
				$11, $12, $13, $14, $15,
				$16, $17, $18
			)
		`,
			transferID.String(), idemKey, fromAcc.ID, toAcc.ID,
			fromAcc.Currency, toAcc.Currency,
			resp.Amount, resp.Fee, resp.FXRate, resp.TargetAmount,
			transferStatus, riskScore, riskDecision,
			nullableString(counterpartyName), nullableString(description),
			http.StatusUnprocessableEntity, respBytes, now,
		)
		if err != nil {
			if isUniqueViolation(err) {
				_ = tx.Rollback(ctx)
				return s.replayFromDB(ctx, idemKey)
			}
			return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("insert blocked transfer: %v", err))
		}

		_, err = tx.Exec(ctx, `
			INSERT INTO outbox_events (aggregate_id, topic, event_type, payload, created_at)
			VALUES ($1, $2, $3, $4, $5)
		`, transferID.String(), domain.TopicPaymentsFlagged, "TRANSFER_BLOCKED", respBytes, now)
		if err != nil {
			return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("insert flagged outbox event: %v", err))
		}

		if err := tx.Commit(ctx); err != nil {
			return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("commit blocked transfer: %v", err))
		}

		if err := s.redis.SetIdempotency(ctx, idemKey, http.StatusUnprocessableEntity, respBytes); err != nil {
			slog.Warn("redis idempotency cache set failed", "err", err)
		}

		return &TransferResult{
			StatusCode: http.StatusUnprocessableEntity,
			Body:       respBytes,
			Replayed:   false,
		}, nil
	}

	// Check sufficient funds before mutating balances or inserting ledger legs.
	totalDebit := amount.Add(fee)
	if fromAcc.Balance.LessThan(totalDebit) {
		return nil, newAppError(
			http.StatusUnprocessableEntity,
			"INSUFFICIENT_FUNDS",
			fmt.Sprintf("available balance %s %s is less than required %s %s", fromAcc.Balance.StringFixed(2), fromAcc.Currency, totalDebit.StringFixed(2), fromAcc.Currency),
		)
	}

	respBytes, err := json.Marshal(resp)
	if err != nil {
		return nil, newAppError(http.StatusInternalServerError, "SERIALIZATION_ERROR", fmt.Sprintf("marshal transfer response: %v", err))
	}

	newFromBalance := fromAcc.Balance.Sub(totalDebit)
	newToBalance := toAcc.Balance.Add(targetAmount)

	// Update customer account balances.
	if _, err := tx.Exec(ctx, `
		UPDATE accounts SET balance = $1::numeric, updated_at = $2 WHERE id = $3
	`, newFromBalance.StringFixed(2), now, fromAcc.ID); err != nil {
		return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("debit source account: %v", err))
	}

	if _, err := tx.Exec(ctx, `
		UPDATE accounts SET balance = $1::numeric, updated_at = $2 WHERE id = $3
	`, newToBalance.StringFixed(2), now, toAcc.ID); err != nil {
		return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("credit destination account: %v", err))
	}

	// Persist transfer record with idempotency response snapshot.
	_, err = tx.Exec(ctx, `
		INSERT INTO transfers (
			id, idempotency_key, from_account_id, to_account_id,
			source_currency, target_currency, amount, fee, fx_rate, target_amount,
			status, risk_score, risk_decision, counterparty_name, description,
			response_status, response_body, created_at
		) VALUES (
			$1, $2, $3, $4,
			$5, $6, $7::numeric, $8::numeric, $9::numeric, $10::numeric,
			$11, $12, $13, $14, $15,
			$16, $17, $18
		)
	`,
		transferID.String(), idemKey, fromAcc.ID, toAcc.ID,
		fromAcc.Currency, toAcc.Currency,
		resp.Amount, resp.Fee, resp.FXRate, resp.TargetAmount,
		transferStatus, riskScore, riskDecision,
		nullableString(counterpartyName), nullableString(description),
		http.StatusCreated, respBytes, now,
	)
	if err != nil {
		if isUniqueViolation(err) {
			_ = tx.Rollback(ctx)
			return s.replayFromDB(ctx, idemKey)
		}
		return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("insert settled transfer: %v", err))
	}

	// Insert balanced double-entry ledger legs (3 legs for domestic, 5 legs for cross-currency FX).
	if fromAcc.Currency == toAcc.Currency {
		feeAccountID := domain.FeeRevenueAccountID(fromAcc.Currency)
		_, err = tx.Exec(ctx, `
			INSERT INTO ledger_entries (transfer_id, account_id, entry_type, leg_type, currency, amount, created_at)
			VALUES
				($1, $2, 'DEBIT',  'PRINCIPAL', $3, $4::numeric, $5),
				($1, $6, 'CREDIT', 'PRINCIPAL', $3, $7::numeric, $5),
				($1, $8, 'CREDIT', 'FEE',       $3, $9::numeric, $5)
		`,
			transferID.String(),
			fromAcc.ID, fromAcc.Currency, totalDebit.StringFixed(2), now,
			toAcc.ID, amount.StringFixed(2),
			feeAccountID, fee.StringFixed(2),
		)
	} else {
		feeAccountID := domain.FeeRevenueAccountID(fromAcc.Currency)
		fxSrcAccountID := domain.FXLiquidityAccountID(fromAcc.Currency)
		fxTgtAccountID := domain.FXLiquidityAccountID(toAcc.Currency)
		_, err = tx.Exec(ctx, `
			INSERT INTO ledger_entries (transfer_id, account_id, entry_type, leg_type, currency, amount, created_at)
			VALUES
				($1, $2,  'DEBIT',  'PRINCIPAL', $3,  $4::numeric,  $5),
				($1, $6,  'CREDIT', 'FX_BRIDGE', $3,  $7::numeric,  $5),
				($1, $8,  'CREDIT', 'FEE',       $3,  $9::numeric,  $5),
				($1, $10, 'DEBIT',  'FX_BRIDGE', $11, $12::numeric, $5),
				($1, $13, 'CREDIT', 'PRINCIPAL', $11, $12::numeric, $5)
		`,
			transferID.String(),
			fromAcc.ID, fromAcc.Currency, totalDebit.StringFixed(2), now,
			fxSrcAccountID, amount.StringFixed(2),
			feeAccountID, fee.StringFixed(2),
			fxTgtAccountID, toAcc.Currency, targetAmount.StringFixed(2),
			toAcc.ID,
		)
	}
	if err != nil {
		return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("insert ledger entries: %v", err))
	}

	// Insert transactional outbox event(s).
	if riskDecision == domain.RiskDecisionReview {
		_, err = tx.Exec(ctx, `
			INSERT INTO outbox_events (aggregate_id, topic, event_type, payload, created_at)
			VALUES
				($1, $2, 'TRANSFER_SETTLED', $3, $4),
				($1, $5, 'TRANSFER_FLAGGED', $3, $4)
		`, transferID.String(), domain.TopicPaymentsSettled, respBytes, now, domain.TopicPaymentsFlagged)
	} else {
		_, err = tx.Exec(ctx, `
			INSERT INTO outbox_events (aggregate_id, topic, event_type, payload, created_at)
			VALUES ($1, $2, 'TRANSFER_SETTLED', $3, $4)
		`, transferID.String(), domain.TopicPaymentsSettled, respBytes, now)
	}
	if err != nil {
		return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("insert outbox events: %v", err))
	}

	if err := tx.Commit(ctx); err != nil {
		return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("commit transfer transaction: %v", err))
	}

	if err := s.redis.SetIdempotency(ctx, idemKey, http.StatusCreated, respBytes); err != nil {
		slog.Warn("redis idempotency cache set failed", "err", err)
	}

	return &TransferResult{
		StatusCode: http.StatusCreated,
		Body:       respBytes,
		Replayed:   false,
	}, nil
}

func (s *TransferService) resolveFXRate(ctx context.Context, tx pgx.Tx, source, target string) (decimal.Decimal, *AppError) {
	if source == target {
		return domain.DecOneRate, nil
	}

	if rate, hit, err := s.redis.GetFXRate(ctx, source, target); err == nil && hit {
		return rate, nil
	} else if err != nil {
		slog.Warn("redis fx lookup failed, falling back to db", "source", source, "target", target, "err", err)
	}

	var rateText string
	err := tx.QueryRow(ctx, `
		SELECT rate::text
		FROM fx_rates
		WHERE source_currency = $1 AND target_currency = $2
	`, source, target).Scan(&rateText)
	if err != nil {
		if errors.Is(err, pgx.ErrNoRows) {
			return decimal.Zero, newAppError(http.StatusBadRequest, "FX_RATE_NOT_FOUND", fmt.Sprintf("no fx rate configured for %s -> %s", source, target))
		}
		return decimal.Zero, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("query fx rate: %v", err))
	}

	rate, err := decimal.NewFromString(rateText)
	if err != nil {
		return decimal.Zero, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("parse fx rate: %v", err))
	}

	if err := s.redis.SetFXRate(ctx, source, target, rate); err != nil {
		slog.Warn("redis fx cache set failed", "source", source, "target", target, "err", err)
	}
	return rate, nil
}

func (s *TransferService) replayFromDB(ctx context.Context, idemKey string) (*TransferResult, *AppError) {
	var (
		status int
		body   []byte
	)
	err := s.pool.QueryRow(ctx, `
		SELECT response_status, response_body
		FROM transfers
		WHERE idempotency_key = $1
	`, idemKey).Scan(&status, &body)
	if err != nil {
		return nil, newAppError(http.StatusInternalServerError, "DB_ERROR", fmt.Sprintf("replay idempotent transfer: %v", err))
	}

	if err := s.redis.SetIdempotency(ctx, idemKey, status, body); err != nil {
		slog.Warn("redis idempotency cache backfill failed", "err", err)
	}

	return &TransferResult{
		StatusCode: status,
		Body:       body,
		Replayed:   true,
	}, nil
}

func isUniqueViolation(err error) bool {
	var pgErr *pgconn.PgError
	return errors.As(err, &pgErr) && pgErr.Code == "23505"
}

func nullableString(s string) *string {
	if s == "" {
		return nil
	}
	return &s
}
