package main

import (
	"context"
	"errors"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"runtime/debug"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/fintech-runtime-bench/go-service/internal/api"
	"github.com/fintech-runtime-bench/go-service/internal/config"
	"github.com/fintech-runtime-bench/go-service/internal/metrics"
	"github.com/fintech-runtime-bench/go-service/internal/sanctions"
	"github.com/fintech-runtime-bench/go-service/internal/service"
	"github.com/fintech-runtime-bench/go-service/internal/store"
	"github.com/fintech-runtime-bench/go-service/internal/worker"
)

func main() {
	logger := slog.New(slog.NewJSONHandler(os.Stdout, &slog.HandlerOptions{Level: slog.LevelInfo}))
	slog.SetDefault(logger)

	configureMemoryLimit()

	cfg := config.Load()
	metrics.Register()

	startLoad := time.Now()
	watchlist, err := sanctions.LoadFromCSV(cfg.SanctionsFile)
	if err != nil {
		slog.Error("failed to load sanctions watchlist", "file", cfg.SanctionsFile, "err", err)
		os.Exit(1)
	}
	slog.Info("loaded sanctions watchlist",
		"file", cfg.SanctionsFile,
		"entries", watchlist.Count(),
		"duration_ms", time.Since(startLoad).Milliseconds(),
	)

	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	var (
		wg          sync.WaitGroup
		handler     *api.Handler
		apiEnabled  bool
		cleanupFns  []func()
	)

	switch cfg.AppMode {
	case "consumer":
		apiEnabled = false
		handler = api.NewHandler(cfg.RuntimeName, watchlist, nil, nil, nil)

		consumer, err := worker.NewClearingConsumer(cfg.KafkaBrokers, cfg.KafkaGroupID, watchlist)
		if err != nil {
			slog.Error("failed to initialize clearing consumer", "err", err)
			os.Exit(1)
		}
		cleanupFns = append(cleanupFns, consumer.Close)

		wg.Add(1)
		go func() {
			defer wg.Done()
			consumer.Run(ctx)
		}()

	case "api":
		apiEnabled = true

		pgPool, err := store.NewPostgresPool(ctx, cfg)
		if err != nil {
			slog.Error("failed to connect to PostgreSQL", "err", err)
			os.Exit(1)
		}
		cleanupFns = append(cleanupFns, pgPool.Close)

		redisStore, err := store.NewRedisStore(ctx, cfg)
		if err != nil {
			slog.Error("failed to connect to Redis", "err", err)
			pgPool.Close()
			os.Exit(1)
		}
		cleanupFns = append(cleanupFns, func() { _ = redisStore.Close() })

		accountSvc := service.NewAccountService(pgPool)
		transferSvc := service.NewTransferService(pgPool, redisStore, watchlist, cfg.RiskVelocityLimit)
		reconSvc := service.NewReconciliationService(pgPool)
		handler = api.NewHandler(cfg.RuntimeName, watchlist, accountSvc, transferSvc, reconSvc)

		if cfg.OutboxEnabled {
			outboxPub, err := worker.NewOutboxPublisher(pgPool, cfg.KafkaBrokers)
			if err != nil {
				slog.Error("failed to initialize outbox publisher", "err", err)
				for _, fn := range cleanupFns {
					fn()
				}
				os.Exit(1)
			}
			cleanupFns = append(cleanupFns, outboxPub.Close)

			wg.Add(1)
			go func() {
				defer wg.Done()
				outboxPub.Run(ctx)
			}()
		}

	default:
		slog.Error("unsupported APP_MODE (expected 'api' or 'consumer')", "app_mode", cfg.AppMode)
		os.Exit(1)
	}

	router := api.NewRouter(handler, apiEnabled)
	srv := &http.Server{
		Addr:              ":" + cfg.Port,
		Handler:           router,
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       15 * time.Second,
		WriteTimeout:      60 * time.Second,
		IdleTimeout:       120 * time.Second,
	}

	errCh := make(chan error, 1)
	go func() {
		slog.Info("starting HTTP server",
			"addr", srv.Addr,
			"runtime", cfg.RuntimeName,
			"mode", cfg.AppMode,
			"db_max_conns", cfg.DBMaxConns,
			"outbox_enabled", cfg.OutboxEnabled,
		)
		if err := srv.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
			errCh <- err
		}
		close(errCh)
	}()

	select {
	case <-ctx.Done():
		slog.Info("shutdown signal received")
	case err := <-errCh:
		if err != nil {
			slog.Error("HTTP server failed", "err", err)
			stop()
		}
	}

	shutdownCtx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	if err := srv.Shutdown(shutdownCtx); err != nil {
		slog.Error("HTTP server graceful shutdown failed", "err", err)
	}

	wg.Wait()
	for i := len(cleanupFns) - 1; i >= 0; i-- {
		cleanupFns[i]()
	}
	slog.Info("service stopped cleanly")
}

// configureMemoryLimit sets Go's soft GC memory limit (GOMEMLIMIT) to 85% of the container
// cgroup memory cap when GOMEMLIMIT is not explicitly provided via environment variable.
func configureMemoryLimit() {
	if strings.TrimSpace(os.Getenv("GOMEMLIMIT")) != "" {
		return
	}

	cgroupPaths := []string{
		"/sys/fs/cgroup/memory.max",
		"/sys/fs/cgroup/memory/memory.limit_in_bytes",
	}

	for _, path := range cgroupPaths {
		raw, err := os.ReadFile(path)
		if err != nil {
			continue
		}
		text := strings.TrimSpace(string(raw))
		if text == "" || text == "max" {
			continue
		}
		limitBytes, err := strconv.ParseInt(text, 10, 64)
		// Ignore unbounded/sentinel cgroup v1 values (>= 1 PiB) or tiny invalid values.
		if err != nil || limitBytes <= 64<<20 || limitBytes >= 1<<50 {
			continue
		}
		softLimit := (limitBytes * 85) / 100
		debug.SetMemoryLimit(softLimit)
		slog.Info("configured dynamic GOMEMLIMIT from cgroup",
			"cgroup_limit_bytes", limitBytes,
			"gomemlimit_bytes", softLimit,
		)
		return
	}
}
