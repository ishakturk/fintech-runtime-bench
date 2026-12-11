package com.fintech.ledger.model;

public record SanctionEntry(
        String entityId,
        String normalizedName,
        String ibanPrefix,
        String countryCode,
        int riskWeight
) {}
