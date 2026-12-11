package com.fintech.ledger.model;

import java.util.UUID;

public enum Currency {
    USD(
        "US",
        UUID.fromString("00000000-0000-0000-0000-000000000001"),
        UUID.fromString("00000000-0000-0000-0000-000000000011"),
        UUID.fromString("00000000-0000-0000-0000-000000000021")
    ),
    EUR(
        "DE",
        UUID.fromString("00000000-0000-0000-0000-000000000002"),
        UUID.fromString("00000000-0000-0000-0000-000000000012"),
        UUID.fromString("00000000-0000-0000-0000-000000000022")
    ),
    GBP(
        "GB",
        UUID.fromString("00000000-0000-0000-0000-000000000003"),
        UUID.fromString("00000000-0000-0000-0000-000000000013"),
        UUID.fromString("00000000-0000-0000-0000-000000000023")
    ),
    TRY(
        "TR",
        UUID.fromString("00000000-0000-0000-0000-000000000004"),
        UUID.fromString("00000000-0000-0000-0000-000000000014"),
        UUID.fromString("00000000-0000-0000-0000-000000000024")
    );

    private final String ibanCountryPrefix;
    private final UUID feeRevenueAccountId;
    private final UUID fxLiquidityAccountId;
    private final UUID equityFundingAccountId;

    Currency(String ibanCountryPrefix, UUID feeRevenueAccountId, UUID fxLiquidityAccountId, UUID equityFundingAccountId) {
        this.ibanCountryPrefix = ibanCountryPrefix;
        this.feeRevenueAccountId = feeRevenueAccountId;
        this.fxLiquidityAccountId = fxLiquidityAccountId;
        this.equityFundingAccountId = equityFundingAccountId;
    }

    public String getIbanCountryPrefix() {
        return ibanCountryPrefix;
    }

    public UUID getFeeRevenueAccountId() {
        return feeRevenueAccountId;
    }

    public UUID getFxLiquidityAccountId() {
        return fxLiquidityAccountId;
    }

    public UUID getEquityFundingAccountId() {
        return equityFundingAccountId;
    }

    public static Currency parse(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim().toUpperCase();
        for (Currency c : values()) {
            if (c.name().equals(trimmed)) {
                return c;
            }
        }
        return null;
    }
}
