package store

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"time"

	"github.com/fintech-runtime-bench/go-service/internal/config"
	"github.com/redis/go-redis/v9"
	"github.com/shopspring/decimal"
)

const (
	idempotencyTTL = 3600 * time.Second
	fxRateTTL      = 60 * time.Second
	velocityWindow = 60 * time.Second
)

type CachedIdempotency struct {
	Status int             `json:"status"`
	Body   json.RawMessage `json:"body"`
}

type RedisStore struct {
	client *redis.Client
}

// NewRedisStore initializes and pings the Redis connection pool.
func NewRedisStore(ctx context.Context, cfg config.Config) (*RedisStore, error) {
	client := redis.NewClient(&redis.Options{
		Addr:         fmt.Sprintf("%s:%s", cfg.RedisHost, cfg.RedisPort),
		PoolSize:     64,
		MinIdleConns: 8,
		DialTimeout:  5 * time.Second,
		ReadTimeout:  3 * time.Second,
		WriteTimeout: 3 * time.Second,
	})

	var lastErr error
	for attempt := 0; attempt < 20; attempt++ {
		pingCtx, cancel := context.WithTimeout(ctx, 2*time.Second)
		lastErr = client.Ping(pingCtx).Err()
		cancel()
		if lastErr == nil {
			return &RedisStore{client: client}, nil
		}
		select {
		case <-ctx.Done():
			_ = client.Close()
			return nil, ctx.Err()
		case <-time.After(500 * time.Millisecond):
		}
	}

	_ = client.Close()
	return nil, fmt.Errorf("redis ping failed after retries: %w", lastErr)
}

func (r *RedisStore) Close() error {
	return r.client.Close()
}

func (r *RedisStore) GetIdempotency(ctx context.Context, key string) (*CachedIdempotency, bool, error) {
	val, err := r.client.Get(ctx, "idem:"+key).Bytes()
	if errors.Is(err, redis.Nil) {
		return nil, false, nil
	}
	if err != nil {
		return nil, false, err
	}
	var cached CachedIdempotency
	if err := json.Unmarshal(val, &cached); err != nil {
		return nil, false, err
	}
	return &cached, true, nil
}

func (r *RedisStore) SetIdempotency(ctx context.Context, key string, status int, body []byte) error {
	payload, err := json.Marshal(CachedIdempotency{
		Status: status,
		Body:   json.RawMessage(body),
	})
	if err != nil {
		return err
	}
	return r.client.Set(ctx, "idem:"+key, payload, idempotencyTTL).Err()
}

func (r *RedisStore) GetFXRate(ctx context.Context, source, target string) (decimal.Decimal, bool, error) {
	val, err := r.client.Get(ctx, fmt.Sprintf("fx:%s:%s", source, target)).Result()
	if errors.Is(err, redis.Nil) {
		return decimal.Zero, false, nil
	}
	if err != nil {
		return decimal.Zero, false, err
	}
	rate, err := decimal.NewFromString(val)
	if err != nil {
		return decimal.Zero, false, err
	}
	return rate, true, nil
}

func (r *RedisStore) SetFXRate(ctx context.Context, source, target string, rate decimal.Decimal) error {
	return r.client.Set(ctx, fmt.Sprintf("fx:%s:%s", source, target), rate.StringFixed(6), fxRateTTL).Err()
}

func (r *RedisStore) IncrementVelocity(ctx context.Context, fromAccountID string) (int64, error) {
	key := "vel:" + fromAccountID
	count, err := r.client.Incr(ctx, key).Result()
	if err != nil {
		return 0, err
	}
	if count == 1 {
		_ = r.client.Expire(ctx, key, velocityWindow).Err()
	}
	return count, nil
}
