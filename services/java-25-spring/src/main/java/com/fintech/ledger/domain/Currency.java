package com.fintech.ledger.domain;

import java.util.Locale;

public enum Currency {
    USD,
    EUR,
    GBP,
    TRY;

    public static Currency fromString(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Currency must not be blank");
        }
        try {
            return Currency.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Unsupported currency: " + value);
        }
    }

    public String ibanCountryPrefix() {
        return switch (this) {
            case USD -> "US";
            case EUR -> "DE";
            case GBP -> "GB";
            case TRY -> "TR";
        };
    }
}
