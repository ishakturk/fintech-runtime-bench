package com.fintech.ledger.domain;

import java.util.Locale;

public enum RiskTier {
    STANDARD,
    HIGH,
    VIP;

    public static RiskTier fromStringOrDefault(String value) {
        if (value == null || value.isBlank()) {
            return STANDARD;
        }
        try {
            return RiskTier.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Unsupported risk_tier: " + value);
        }
    }
}
