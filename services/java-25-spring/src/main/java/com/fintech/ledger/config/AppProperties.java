package com.fintech.ledger.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app")
public record AppProperties(
        String runtime,
        String mode,
        String sanctionsFile,
        long riskVelocityLimit,
        boolean outboxEnabled,
        String kafkaBrokers,
        String kafkaGroupId,
        boolean aotTraining
) {
    public boolean isApiMode() {
        return mode == null || mode.isBlank() || "api".equalsIgnoreCase(mode.trim());
    }

    public boolean isConsumerMode() {
        return mode != null && "consumer".equalsIgnoreCase(mode.trim());
    }
}
