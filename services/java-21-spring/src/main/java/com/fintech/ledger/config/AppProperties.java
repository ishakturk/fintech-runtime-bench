package com.fintech.ledger.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app")
public record AppProperties(
        String runtimeName,
        String mode,
        String sanctionsFile,
        long riskVelocityLimit,
        boolean outboxEnabled,
        Kafka kafka
) {
    public record Kafka(
            String brokers,
            String groupId
    ) {}

    public boolean isApiMode() {
        return mode == null || "api".equalsIgnoreCase(mode.trim());
    }

    public boolean isConsumerMode() {
        return "consumer".equalsIgnoreCase(mode == null ? "" : mode.trim());
    }
}
