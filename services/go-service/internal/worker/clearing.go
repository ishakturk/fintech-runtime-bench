package worker

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"strings"

	"github.com/fintech-runtime-bench/go-service/internal/domain"
	"github.com/fintech-runtime-bench/go-service/internal/metrics"
	"github.com/fintech-runtime-bench/go-service/internal/sanctions"
	"github.com/shopspring/decimal"
	"github.com/twmb/franz-go/pkg/kgo"
)

const clearingPollBatchSize = 500

// ClearingEvent models incoming JSON events on payments.clearing.in.
type ClearingEvent struct {
	TransferID       string          `json:"transfer_id"`
	EventID          string          `json:"event_id"`
	FromName         string          `json:"from_name"`
	ToName           string          `json:"to_name"`
	SenderName       string          `json:"sender_name"`
	ReceiverName     string          `json:"receiver_name"`
	OwnerName        string          `json:"owner_name"`
	CounterpartyName string          `json:"counterparty_name"`
	IBAN             string          `json:"iban"`
	FromIBAN         string          `json:"from_iban"`
	ToIBAN           string          `json:"to_iban"`
	Currency         string          `json:"currency"`
	SourceCurrency   string          `json:"source_currency"`
	TargetCurrency   string          `json:"target_currency"`
	Amount           decimal.Decimal `json:"amount"`
}

// ClearingConsumer drains payments.clearing.in, runs inline sanctions + fee evaluation,
// increments clearing_messages_processed_total, and commits offsets in batches.
type ClearingConsumer struct {
	client    *kgo.Client
	watchlist *sanctions.Watchlist
}

func NewClearingConsumer(brokers []string, groupID string, watchlist *sanctions.Watchlist) (*ClearingConsumer, error) {
	client, err := kgo.NewClient(
		kgo.SeedBrokers(brokers...),
		kgo.ConsumerGroup(groupID),
		kgo.ConsumeTopics(domain.TopicClearingIn),
		kgo.ConsumeResetOffset(kgo.NewOffset().AtStart()),
		kgo.DisableAutoCommit(),
	)
	if err != nil {
		return nil, fmt.Errorf("create kafka consumer client: %w", err)
	}
	return &ClearingConsumer{
		client:    client,
		watchlist: watchlist,
	}, nil
}

func (c *ClearingConsumer) Close() {
	c.client.Close()
}

// Run consumes clearing batches until ctx is cancelled.
func (c *ClearingConsumer) Run(ctx context.Context) {
	slog.Info("async clearing consumer started", "topic", domain.TopicClearingIn)

	for {
		fetches := c.client.PollRecords(ctx, clearingPollBatchSize)
		if fetches.IsClientClosed() || ctx.Err() != nil {
			slog.Info("async clearing consumer stopping")
			return
		}

		if errs := fetches.Errors(); len(errs) > 0 {
			for _, fe := range errs {
				if !errors.Is(fe.Err, context.Canceled) {
					slog.Error("clearing consumer fetch error", "topic", fe.Topic, "partition", fe.Partition, "err", fe.Err)
				}
			}
		}

		processed := 0
		iter := fetches.RecordIter()
		for !iter.Done() {
			rec := iter.Next()
			c.processRecord(rec.Value)
			processed++
		}

		if processed > 0 {
			if err := c.client.CommitUncommittedOffsets(ctx); err != nil {
				if ctx.Err() == nil {
					slog.Error("clearing consumer commit error", "err", err)
				}
				continue
			}
			metrics.ClearingMessagesProcessedTotal.Add(float64(processed))
		}
	}
}

func (c *ClearingConsumer) processRecord(payload []byte) {
	var ev ClearingEvent
	if err := json.Unmarshal(payload, &ev); err != nil {
		slog.Warn("skipping malformed clearing event", "err", err)
		return
	}

	_ = c.watchlist.ScreenNamesAndIBANs(
		[]string{
			ev.FromName,
			ev.ToName,
			ev.SenderName,
			ev.ReceiverName,
			ev.OwnerName,
			ev.CounterpartyName,
		},
		[]string{
			ev.IBAN,
			ev.FromIBAN,
			ev.ToIBAN,
		},
	)

	srcCurr := strings.ToUpper(strings.TrimSpace(ev.SourceCurrency))
	if srcCurr == "" {
		srcCurr = strings.ToUpper(strings.TrimSpace(ev.Currency))
	}
	if srcCurr == "" {
		srcCurr = domain.CurrencyUSD
	}

	tgtCurr := strings.ToUpper(strings.TrimSpace(ev.TargetCurrency))
	if tgtCurr == "" {
		tgtCurr = srcCurr
	}

	if ev.Amount.GreaterThan(domain.DecZero) {
		_ = domain.CalculateFee(ev.Amount, srcCurr, tgtCurr)
	}
}
