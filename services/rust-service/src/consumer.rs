use std::str::FromStr;
use std::sync::Arc;
use std::time::{Duration, Instant};

use rdkafka::{
    config::ClientConfig,
    consumer::{CommitMode, Consumer, StreamConsumer},
    Message,
};
use rust_decimal::Decimal;
use rust_decimal_macros::dec;
use serde::Deserialize;
use tokio::sync::watch;

use crate::{ledger::calculate_fee, metrics::Metrics, sanctions::SanctionsIndex};

const CLEARING_TOPIC: &str = "payments.clearing.in";
const COMMIT_BATCH_SIZE: u64 = 250;
const COMMIT_MAX_INTERVAL: Duration = Duration::from_millis(500);

#[derive(Debug, Deserialize)]
struct ClearingEvent {
    #[serde(default, alias = "from_owner_name", alias = "from_name")]
    sender_name: Option<String>,
    #[serde(default, alias = "to_owner_name", alias = "to_name")]
    receiver_name: Option<String>,
    #[serde(default)]
    counterparty_name: Option<String>,
    #[serde(default, alias = "from_iban")]
    sender_iban: Option<String>,
    #[serde(default, alias = "to_iban")]
    receiver_iban: Option<String>,
    #[serde(default, alias = "currency")]
    source_currency: Option<String>,
    #[serde(default)]
    target_currency: Option<String>,
    #[serde(default)]
    amount: Option<serde_json::Value>,
}

impl ClearingEvent {
    fn parsed_amount(&self) -> Decimal {
        match &self.amount {
            Some(serde_json::Value::String(s)) => Decimal::from_str(s.trim()).unwrap_or(dec!(100.00)),
            Some(serde_json::Value::Number(n)) => Decimal::from_str(&n.to_string()).unwrap_or(dec!(100.00)),
            _ => dec!(100.00),
        }
    }
}

pub async fn run_clearing_consumer(
    brokers: String,
    group_id: String,
    sanctions: Arc<SanctionsIndex>,
    metrics: Arc<Metrics>,
    mut shutdown: watch::Receiver<bool>,
) {
    let consumer: StreamConsumer = match ClientConfig::new()
        .set("bootstrap.servers", &brokers)
        .set("group.id", &group_id)
        .set("auto.offset.reset", "earliest")
        .set("enable.auto.commit", "false")
        .set("enable.auto.offset.store", "false")
        .set("session.timeout.ms", "15000")
        .set("fetch.min.bytes", "1")
        .set("fetch.wait.max.ms", "100")
        .create()
    {
        Ok(c) => c,
        Err(err) => {
            tracing::error!(error = %err, "Failed to create Redpanda clearing consumer");
            return;
        }
    };

    if let Err(err) = consumer.subscribe(&[CLEARING_TOPIC]) {
        tracing::error!(error = %err, topic = CLEARING_TOPIC, "Failed to subscribe to clearing topic");
        return;
    }

    tracing::info!(
        brokers = %brokers,
        group_id = %group_id,
        topic = CLEARING_TOPIC,
        "Async clearing consumer started"
    );

    let mut uncommitted: u64 = 0;
    let mut last_commit = Instant::now();
    let mut flush_timer = tokio::time::interval(COMMIT_MAX_INTERVAL);
    flush_timer.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);

    loop {
        tokio::select! {
            _ = shutdown.changed() => {
                if *shutdown.borrow() {
                    if uncommitted > 0 {
                        if let Err(err) = consumer.commit_consumer_state(CommitMode::Sync) {
                            tracing::warn!(error = %err, "Final clearing offset commit failed");
                        }
                    }
                    tracing::info!("Async clearing consumer shutting down");
                    break;
                }
            }
            _ = flush_timer.tick() => {
                if uncommitted > 0 && last_commit.elapsed() >= COMMIT_MAX_INTERVAL {
                    if let Err(err) = consumer.commit_consumer_state(CommitMode::Async) {
                        tracing::warn!(error = %err, "Periodic clearing offset commit failed");
                    } else {
                        uncommitted = 0;
                        last_commit = Instant::now();
                    }
                }
            }
            msg_res = consumer.recv() => {
                match msg_res {
                    Ok(msg) => {
                        if let Some(payload) = msg.payload() {
                            process_clearing_payload(payload, &sanctions);
                        }
                        metrics.clearing_messages_processed_total.inc();

                        if let Err(err) = consumer.store_offset_from_message(&msg) {
                            tracing::warn!(error = %err, "Failed to store clearing message offset");
                        } else {
                            uncommitted += 1;
                            if uncommitted >= COMMIT_BATCH_SIZE {
                                if let Err(err) = consumer.commit_consumer_state(CommitMode::Async) {
                                    tracing::warn!(error = %err, "Batch clearing offset commit failed");
                                } else {
                                    uncommitted = 0;
                                    last_commit = Instant::now();
                                }
                            }
                        }
                    }
                    Err(err) => {
                        tracing::warn!(error = %err, "Kafka consumer receive error");
                        tokio::time::sleep(Duration::from_millis(200)).await;
                    }
                }
            }
        }
    }
}

fn process_clearing_payload(payload: &[u8], sanctions: &SanctionsIndex) {
    let event = match serde_json::from_slice::<ClearingEvent>(payload) {
        Ok(ev) => ev,
        Err(err) => {
            tracing::debug!(error = %err, "Skipping malformed clearing JSON payload");
            return;
        }
    };

    let mut names: Vec<&str> = Vec::with_capacity(3);
    if let Some(ref s) = event.sender_name {
        names.push(s.as_str());
    }
    if let Some(ref r) = event.receiver_name {
        names.push(r.as_str());
    }
    if let Some(ref c) = event.counterparty_name {
        names.push(c.as_str());
    }

    let mut ibans: Vec<&str> = Vec::with_capacity(2);
    if let Some(ref s) = event.sender_iban {
        ibans.push(s.as_str());
    }
    if let Some(ref r) = event.receiver_iban {
        ibans.push(r.as_str());
    }

    let risk_weight = sanctions.max_risk_weight(&names, &ibans);
    let src_cur = event.source_currency.as_deref().unwrap_or("USD");
    let tgt_cur = event.target_currency.as_deref().unwrap_or(src_cur);
    let amount = event.parsed_amount();
    let fee = calculate_fee(amount, src_cur, tgt_cur);

    // Prevent the compiler from ever eliding the benchmarked screening + fee work
    std::hint::black_box((risk_weight, fee));
}
