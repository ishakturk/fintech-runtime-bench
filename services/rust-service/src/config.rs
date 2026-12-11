use std::env;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum AppMode {
    Api,
    Consumer,
}

#[derive(Debug, Clone)]
pub struct Config {
    pub port: u16,
    pub runtime_name: String,
    pub app_mode: AppMode,
    pub db_host: String,
    pub db_port: u16,
    pub db_name: String,
    pub db_user: String,
    pub db_password: String,
    pub db_max_conns: u32,
    pub redis_host: String,
    pub redis_port: u16,
    pub kafka_brokers: String,
    pub kafka_group_id: String,
    pub sanctions_file: String,
    pub risk_velocity_limit: i64,
    pub outbox_enabled: bool,
}

impl Config {
    pub fn from_env() -> Self {
        let app_mode = match env_or("APP_MODE", "api").to_lowercase().as_str() {
            "consumer" => AppMode::Consumer,
            _ => AppMode::Api,
        };

        let outbox_enabled = match env_or("OUTBOX_ENABLED", "true").to_lowercase().as_str() {
            "false" | "0" | "no" => false,
            _ => true,
        };

        Self {
            port: env_parse("PORT", 8080),
            runtime_name: env_or("RUNTIME_NAME", "rust-service"),
            app_mode,
            db_host: env_or("DB_HOST", "localhost"),
            db_port: env_parse("DB_PORT", 5432),
            db_name: env_or("DB_NAME", "fintech"),
            db_user: env_or("DB_USER", "fintech"),
            db_password: env_or("DB_PASSWORD", "fintech"),
            db_max_conns: env_parse("DB_MAX_CONNS", 25),
            redis_host: env_or("REDIS_HOST", "localhost"),
            redis_port: env_parse("REDIS_PORT", 6379),
            kafka_brokers: env_or("KAFKA_BROKERS", "redpanda:9092"),
            kafka_group_id: env_or("KAFKA_GROUP_ID", "clearing-worker"),
            sanctions_file: env_or("SANCTIONS_FILE", "/data/sanctions_watchlist.csv"),
            risk_velocity_limit: env_parse("RISK_VELOCITY_LIMIT", 50),
            outbox_enabled,
        }
    }

    pub fn redis_url(&self) -> String {
        format!("redis://{}:{}", self.redis_host, self.redis_port)
    }
}

fn env_or(key: &str, default: &str) -> String {
    env::var(key)
        .ok()
        .map(|v| v.trim().to_string())
        .filter(|v| !v.is_empty())
        .unwrap_or_else(|| default.to_string())
}

fn env_parse<T: std::str::FromStr>(key: &str, default: T) -> T {
    env::var(key)
        .ok()
        .and_then(|v| v.trim().parse::<T>().ok())
        .unwrap_or(default)
}
