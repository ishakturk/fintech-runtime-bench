package com.fintech.ledger.domain;

public record SanctionEntry(
        String entityId,
        String normalizedName,
        String ibanPrefix,
        String countryCode,
        int riskWeight
) {
}
