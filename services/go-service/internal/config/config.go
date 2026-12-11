package config

import (
	"os"
	"strconv"
	"strings"
)

// Config holds all service configuration loaded from shared benchmark environment variables.
type Config struct {
	Port              string
	RuntimeName       string
	AppMode           string
	DBHost            string
	DBPort            string
	DBName            string
	DBUser            string
	DBPassword        string
	DBMaxConns        int32
	RedisHost         string
	RedisPort         string
	KafkaBrokers      []string
	KafkaGroupID      string
	SanctionsFile     string
	RiskVelocityLimit int64
	OutboxEnabled     bool
}

// Load parses configuration from environment variables with spec-defined defaults.
func Load() Config {
	rawBrokers := getEnv("KAFKA_BROKERS", "redpanda:9092")
	var brokers []string
	for _, b := range strings.Split(rawBrokers, ",") {
		if trimmed := strings.TrimSpace(b); trimmed != "" {
			brokers = append(brokers, trimmed)
		}
	}
	if len(brokers) == 0 {
		brokers = []string{"redpanda:9092"}
	}

	return Config{
		Port:              getEnv("PORT", "8080"),
		RuntimeName:       getEnv("RUNTIME_NAME", "go-service"),
		AppMode:           strings.ToLower(getEnv("APP_MODE", "api")),
		DBHost:            getEnv("DB_HOST", "localhost"),
		DBPort:            getEnv("DB_PORT", "5432"),
		DBName:            getEnv("DB_NAME", "fintech"),
		DBUser:            getEnv("DB_USER", "fintech"),
		DBPassword:        getEnv("DB_PASSWORD", "fintech"),
		DBMaxConns:        int32(getEnvInt("DB_MAX_CONNS", 25)),
		RedisHost:         getEnv("REDIS_HOST", "localhost"),
		RedisPort:         getEnv("REDIS_PORT", "6379"),
		KafkaBrokers:      brokers,
		KafkaGroupID:      getEnv("KAFKA_GROUP_ID", "clearing-worker"),
		SanctionsFile:     getEnv("SANCTIONS_FILE", "/data/sanctions_watchlist.csv"),
		RiskVelocityLimit: int64(getEnvInt("RISK_VELOCITY_LIMIT", 50)),
		OutboxEnabled:     getEnvBool("OUTBOX_ENABLED", true),
	}
}

func getEnv(key, fallback string) string {
	if v := strings.TrimSpace(os.Getenv(key)); v != "" {
		return v
	}
	return fallback
}

func getEnvInt(key string, fallback int) int {
	v := strings.TrimSpace(os.Getenv(key))
	if v == "" {
		return fallback
	}
	n, err := strconv.Atoi(v)
	if err != nil || n <= 0 {
		return fallback
	}
	return n
}

func getEnvBool(key string, fallback bool) bool {
	v := strings.TrimSpace(strings.ToLower(os.Getenv(key)))
	if v == "" {
		return fallback
	}
	switch v {
	case "true", "1", "yes":
		return true
	case "false", "0", "no":
		return false
	default:
		return fallback
	}
}
