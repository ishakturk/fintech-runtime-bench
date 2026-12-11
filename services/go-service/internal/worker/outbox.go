package worker

import (
	"context"
	"fmt"
	"log/slog"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/twmb/franz-go/pkg/kgo"
)

const (
	outboxPollInterval = 200 * time.Millisecond
	outboxBatchSize    = 100
)

type outboxEvent struct {
	ID          int64
	AggregateID string
	Topic       string
	EventType   string
	Payload     []byte
}

// OutboxPublisher polls unpublished outbox_events and publishes them reliably to Redpanda.
type OutboxPublisher struct {
	pool   *pgxpool.Pool
	client *kgo.Client
}

func NewOutboxPublisher(pool *pgxpool.Pool, brokers []string) (*OutboxPublisher, error) {
	client, err := kgo.NewClient(
		kgo.SeedBrokers(brokers...),
		kgo.ProduceRequestTimeout(10*time.Second),
		kgo.ProducerBatchCompression(kgo.NoCompression()),
	)
	if err != nil {
		return nil, fmt.Errorf("create kafka producer client: %w", err)
	}
	return &OutboxPublisher{
		pool:   pool,
		client: client,
	}, nil
}

func (p *OutboxPublisher) Close() {
	p.client.Close()
}

// Run polls the outbox table every 200ms until ctx is cancelled.
func (p *OutboxPublisher) Run(ctx context.Context) {
	ticker := time.NewTicker(outboxPollInterval)
	defer ticker.Stop()

	slog.Info("transactional outbox publisher started", "interval_ms", outboxPollInterval.Milliseconds())

	for {
		select {
		case <-ctx.Done():
			slog.Info("transactional outbox publisher stopping")
			return
		case <-ticker.C:
			for {
				published, err := p.publishBatch(ctx)
				if err != nil {
					if ctx.Err() != nil {
						return
					}
					slog.Error("outbox publish batch failed", "err", err)
					break
				}
				if published < outboxBatchSize {
					break
				}
			}
		}
	}
}

func (p *OutboxPublisher) publishBatch(ctx context.Context) (int, error) {
	batchCtx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()

	tx, err := p.pool.Begin(batchCtx)
	if err != nil {
		return 0, fmt.Errorf("begin outbox tx: %w", err)
	}
	defer tx.Rollback(batchCtx)

	rows, err := tx.Query(batchCtx, `
		SELECT id, aggregate_id::text, topic, event_type, payload
		FROM outbox_events
		WHERE published_at IS NULL
		ORDER BY id ASC
		LIMIT $1
		FOR UPDATE SKIP LOCKED
	`, outboxBatchSize)
	if err != nil {
		return 0, fmt.Errorf("select outbox events: %w", err)
	}

	events := make([]outboxEvent, 0, outboxBatchSize)
	for rows.Next() {
		var ev outboxEvent
		if err := rows.Scan(&ev.ID, &ev.AggregateID, &ev.Topic, &ev.EventType, &ev.Payload); err != nil {
			rows.Close()
			return 0, fmt.Errorf("scan outbox event: %w", err)
		}
		events = append(events, ev)
	}
	rows.Close()
	if err := rows.Err(); err != nil {
		return 0, fmt.Errorf("iterate outbox events: %w", err)
	}

	if len(events) == 0 {
		return 0, nil
	}

	records := make([]*kgo.Record, len(events))
	ids := make([]int64, len(events))
	for i, ev := range events {
		ids[i] = ev.ID
		records[i] = &kgo.Record{
			Topic: ev.Topic,
			Key:   []byte(ev.AggregateID),
			Value: ev.Payload,
			Headers: []kgo.RecordHeader{
				{Key: "event_type", Value: []byte(ev.EventType)},
			},
		}
	}

	if err := p.client.ProduceSync(batchCtx, records...).FirstErr(); err != nil {
		return 0, fmt.Errorf("produce outbox batch to kafka: %w", err)
	}

	if _, err := tx.Exec(batchCtx, `
		UPDATE outbox_events
		SET published_at = NOW()
		WHERE id = ANY($1)
	`, ids); err != nil {
		return 0, fmt.Errorf("mark outbox events published: %w", err)
	}

	if err := tx.Commit(batchCtx); err != nil {
		return 0, fmt.Errorf("commit outbox tx: %w", err)
	}

	return len(events), nil
}
