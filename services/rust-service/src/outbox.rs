use std::time::Duration;

use futures::future::join_all;
use rdkafka::{
    config::ClientConfig,
    producer::{FutureProducer, FutureRecord},
};
use sqlx::{FromRow, PgPool};
use tokio::sync::watch;
use uuid::Uuid;

const POLL_INTERVAL: Duration = Duration::from_millis(200);
const BATCH_SIZE: i64 = 100;
const PRODUCE_TIMEOUT: Duration = Duration::from_secs(5);

#[derive(Debug, FromRow)]
struct OutboxRow {
    id: i64,
    aggregate_id: Uuid,
    topic: String,
    payload: String,
}

pub fn create_producer(brokers: &str) -> anyhow::Result<FutureProducer> {
    let producer: FutureProducer = ClientConfig::new()
        .set("bootstrap.servers", brokers)
        .set("message.timeout.ms", "5000")
        .set("acks", "1")
        .set("linger.ms", "5")
        .create()?;
    Ok(producer)
}

pub async fn run_outbox_worker(
    pool: PgPool,
    brokers: String,
    mut shutdown: watch::Receiver<bool>,
) {
    let producer = match create_producer(&brokers) {
        Ok(p) => p,
        Err(err) => {
            tracing::error!(error = %err, brokers = %brokers, "Failed to initialize Kafka outbox producer");
            return;
        }
    };

    tracing::info!(brokers = %brokers, "Transactional outbox publisher started (200ms interval)");
    let mut ticker = tokio::time::interval(POLL_INTERVAL);
    ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);

    loop {
        tokio::select! {
            _ = shutdown.changed() => {
                if *shutdown.borrow() {
                    tracing::info!("Outbox publisher shutting down");
                    break;
                }
            }
            _ = ticker.tick() => {
                // Drain full batches promptly while backlog exists
                loop {
                    if *shutdown.borrow() {
                        break;
                    }
                    match publish_batch(&pool, &producer).await {
                        Ok(processed) if processed >= BATCH_SIZE as usize => continue,
                        Ok(_) => break,
                        Err(err) => {
                            tracing::warn!(error = %err, "Outbox batch publish failed; will retry");
                            break;
                        }
                    }
                }
            }
        }
    }
}

async fn publish_batch(pool: &PgPool, producer: &FutureProducer) -> anyhow::Result<usize> {
    let mut tx = pool.begin().await?;

    let rows: Vec<OutboxRow> = sqlx::query_as(
        r#"
        SELECT id, aggregate_id, topic, payload::text AS payload
        FROM outbox_events
        WHERE published_at IS NULL
        ORDER BY id ASC
        LIMIT $1
        FOR UPDATE SKIP LOCKED
        "#,
    )
    .bind(BATCH_SIZE)
    .fetch_all(&mut *tx)
    .await?;

    if rows.is_empty() {
        tx.rollback().await?;
        return Ok(0);
    }

    let send_futures = rows.iter().map(|row| {
        let key = row.aggregate_id.to_string();
        let topic = row.topic.as_str();
        let payload = row.payload.as_str();
        let row_id = row.id;
        async move {
            let record = FutureRecord::to(topic).key(&key).payload(payload);
            match producer.send(record, PRODUCE_TIMEOUT).await {
                Ok(_) => Ok(row_id),
                Err((err, _)) => Err((row_id, topic.to_string(), err)),
            }
        }
    });

    let results = join_all(send_futures).await;
    let mut published_ids = Vec::with_capacity(rows.len());

    for res in results {
        match res {
            Ok(id) => published_ids.push(id),
            Err((id, topic, err)) => {
                tracing::warn!(
                    outbox_id = id,
                    topic = %topic,
                    error = %err,
                    "Failed to deliver outbox message to Redpanda"
                );
            }
        }
    }

    if !published_ids.is_empty() {
        sqlx::query("UPDATE outbox_events SET published_at = NOW() WHERE id = ANY($1)")
            .bind(&published_ids)
            .execute(&mut *tx)
            .await?;
    }

    tx.commit().await?;
    Ok(published_ids.len())
}
