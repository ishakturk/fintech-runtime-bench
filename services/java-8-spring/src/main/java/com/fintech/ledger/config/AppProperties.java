package com.fintech.ledger.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app")
public class AppProperties {

    private String runtimeName = "java-8-spring";
    private String mode = "api";
    private String sanctionsFile = "/data/sanctions_watchlist.csv";
    private long riskVelocityLimit = 50L;
    private boolean outboxEnabled = true;
    private String kafkaBrokers = "redpanda:9092";
    private String kafkaGroupId = "clearing-worker";

    public String getRuntimeName() {
        return runtimeName;
    }

    public void setRuntimeName(String runtimeName) {
        this.runtimeName = runtimeName;
    }

    public String getMode() {
        return mode;
    }

    public void setMode(String mode) {
        this.mode = mode;
    }

    public boolean isApiMode() {
        return "api".equalsIgnoreCase(mode);
    }

    public boolean isConsumerMode() {
        return "consumer".equalsIgnoreCase(mode);
    }

    public String getSanctionsFile() {
        return sanctionsFile;
    }

    public void setSanctionsFile(String sanctionsFile) {
        this.sanctionsFile = sanctionsFile;
    }

    public long getRiskVelocityLimit() {
        return riskVelocityLimit;
    }

    public void setRiskVelocityLimit(long riskVelocityLimit) {
        this.riskVelocityLimit = riskVelocityLimit;
    }

    public boolean isOutboxEnabled() {
        return outboxEnabled;
    }

    public void setOutboxEnabled(boolean outboxEnabled) {
        this.outboxEnabled = outboxEnabled;
    }

    public String getKafkaBrokers() {
        return kafkaBrokers;
    }

    public void setKafkaBrokers(String kafkaBrokers) {
        this.kafkaBrokers = kafkaBrokers;
    }

    public String getKafkaGroupId() {
        return kafkaGroupId;
    }

    public void setKafkaGroupId(String kafkaGroupId) {
        this.kafkaGroupId = kafkaGroupId;
    }
}
