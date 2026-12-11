mod config;
mod consumer;
mod error;
mod handlers;
mod ledger;
mod metrics;
mod models;
mod outbox;
mod sanctions;

use std::net::SocketAddr;
use std::sync::Arc;
use std::time::Duration;

use anyhow::Context;
use axum::{
    middleware,
    routing::{get, post},
    Router,
};
use sqlx::postgres::{PgConnectOptions, PgPoolOptions, PgSslMode};
use tokio::sync::watch;
use tracing_subscriber::{layer::SubscriberExt, util::SubscriberInitExt, EnvFilter};

use crate::{
    config::{AppMode, Config},
    handlers::{AppState, RedisPool},
    metrics::Metrics,
    sanctions::SanctionsIndex,
};

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    tracing_subscriber::registry()
        .with(
            EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| EnvFilter::new("info,sqlx::query=warn")),
        )
        .with(tracing_subscriber::fmt::layer())
        .init();

    let config = Config::from_env();
    tracing::info!(
        runtime = %config.runtime_name,
        mode = ?config.app_mode,
        port = config.port,
        "Starting FinTech Payment & Double-Entry Ledger service"
    );

    // 1. Load 50,000-entry sanctions watchlist into memory
    let sanctions = Arc::new(
        SanctionsIndex::load_from_csv(&config.sanctions_file)
            .with_context(|| format!("Failed to load sanctions file {}", config.sanctions_file))?,
    );
    tracing::info!(
        sanctions_loaded = sanctions.len(),
        file = %config.sanctions_file,
        "Sanctions watchlist loaded into memory"
    );

    // 2. Initialize Prometheus metrics registry
    let metrics = Arc::new(Metrics::new().context("Failed to initialize Prometheus metrics")?);

    let (shutdown_tx, shutdown_rx) = watch::channel(false);
    let mut bg_handles = Vec::new();

    // 3. Initialize infrastructure pools depending on APP_MODE
    let (db, redis) = match config.app_mode {
        AppMode::Api => {
            let connect_opts = PgConnectOptions::new()
                .host(&config.db_host)
                .port(config.db_port)
                .database(&config.db_name)
                .username(&config.db_user)
                .password(&config.db_password)
                .ssl_mode(PgSslMode::Disable);

            let pool = PgPoolOptions::new()
                .max_connections(config.db_max_conns)
                .min_connections(2.min(config.db_max_conns))
                .acquire_timeout(Duration::from_secs(15))
                .connect_with(connect_opts)
                .await
                .context("Failed to connect to PostgreSQL")?;
            tracing::info!(
                host = %config.db_host,
                port = config.db_port,
                db = %config.db_name,
                max_conns = config.db_max_conns,
                "Connected to PostgreSQL"
            );

            let redis_url = config.redis_url();
            let redis_client =
                redis::Client::open(redis_url.as_str()).context("Invalid Redis URL")?;
            let mut redis_conns = Vec::with_capacity(8);
            for _ in 0..8 {
                let conn = redis_client
                    .get_multiplexed_async_connection()
                    .await
                    .context("Failed to connect to Redis")?;
                redis_conns.push(conn);
            }
            let redis_pool = RedisPool::new(redis_conns);
            tracing::info!(url = %redis_url, pool_size = 8, "Connected to Redis pool");

            if config.outbox_enabled {
                let outbox_pool = pool.clone();
                let brokers = config.kafka_brokers.clone();
                let rx = shutdown_rx.clone();
                bg_handles.push(tokio::spawn(async move {
                    outbox::run_outbox_worker(outbox_pool, brokers, rx).await;
                }));
            }

            (Some(pool), Some(redis_pool))
        }
        AppMode::Consumer => {
            let brokers = config.kafka_brokers.clone();
            let group_id = config.kafka_group_id.clone();
            let consumer_sanctions = Arc::clone(&sanctions);
            let consumer_metrics = Arc::clone(&metrics);
            let rx = shutdown_rx.clone();
            bg_handles.push(tokio::spawn(async move {
                consumer::run_clearing_consumer(
                    brokers,
                    group_id,
                    consumer_sanctions,
                    consumer_metrics,
                    rx,
                )
                .await;
            }));
            (None, None)
        }
    };

    let state = Arc::new(AppState {
        config: config.clone(),
        db,
        redis,
        sanctions,
        metrics,
    });

    let app = build_router(Arc::clone(&state), config.app_mode);

    let addr = SocketAddr::from(([0, 0, 0, 0], config.port));
    let listener = tokio::net::TcpListener::bind(addr)
        .await
        .with_context(|| format!("Failed to bind TCP listener on {addr}"))?;
    tracing::info!(addr = %addr, "HTTP server listening");

    axum::serve(listener, app)
        .with_graceful_shutdown(shutdown_signal(shutdown_tx))
        .await
        .context("HTTP server error")?;

    for handle in bg_handles {
        let _ = handle.await;
    }

    tracing::info!("Service stopped cleanly");
    Ok(())
}

fn build_router(state: Arc<AppState>, mode: AppMode) -> Router {
    let mut router = Router::new()
        .route("/health", get(handlers::health))
        .route("/metrics", get(metrics::metrics_handler));

    if mode == AppMode::Api {
        router = router
            .route("/api/v1/accounts", post(handlers::create_account))
            .route("/api/v1/transfers", post(handlers::create_transfer))
            .route(
                "/api/v1/accounts/{id}/statement",
                get(handlers::get_statement),
            )
            .route(
                "/api/v1/reconciliation/run",
                post(handlers::run_reconciliation),
            );
    }

    router
        .route_layer(middleware::from_fn_with_state(
            Arc::clone(&state),
            metrics::track_metrics,
        ))
        .with_state(state)
}

async fn shutdown_signal(shutdown_tx: watch::Sender<bool>) {
    let ctrl_c = async {
        let _ = tokio::signal::ctrl_c().await;
    };

    #[cfg(unix)]
    let terminate = async {
        if let Ok(mut sig) =
            tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate())
        {
            sig.recv().await;
        }
    };

    #[cfg(not(unix))]
    let terminate = std::future::pending::<()>();

    tokio::select! {
        _ = ctrl_c => {},
        _ = terminate => {},
    }

    tracing::info!("Shutdown signal received");
    let _ = shutdown_tx.send(true);
}
