package com.fintech.ledger.model;

import com.fintech.ledger.exception.ApiException;
import org.springframework.http.HttpStatus;

import java.util.Locale;
import java.util.UUID;

public enum Currency {
    USD(
            UUID.fromString("00000000-0000-0000-0000-000000000001"),
            UUID.fromString("00000000-0000-0000-0000-000000000011"),
            UUID.fromString("00000000-0000-0000-0000-000000000021"),
            "US00"
    ),
    EUR(
            UUID.fromString("00000000-0000-0000-0000-000000000002"),
            UUID.fromString("00000000-0000-0000-0000-000000000012"),
            UUID.fromString("00000000-0000-0000-0000-000000000022"),
            "EU00"
    ),
    GBP(
            UUID.fromString("00000000-0000-0000-0000-000000000003"),
            UUID.fromString("00000000-0000-0000-0000-000000000013"),
            UUID.fromString("00000000-0000-0000-0000-000000000023"),
            "GB00"
    ),
    TRY(
            UUID.fromString("00000000-0000-0000-0000-000000000004"),
            UUID.fromString("00000000-0000-0000-0000-000000000014"),
            UUID.fromString("00000000-0000-0000-0000-000000000024"),
            "TR00"
    );

    private final UUID feeRevenueAccountId;
    private final UUID fxLiquidityAccountId;
    private final UUID equityFundingAccountId;
    private final String ibanPrefix;

    Currency(UUID feeRevenueAccountId, UUID fxLiquidityAccountId, UUID equityFundingAccountId, String ibanPrefix) {
        this.feeRevenueAccountId = feeRevenueAccountId;
        this.fxLiquidityAccountId = fxLiquidityAccountId;
        this.equityFundingAccountId = equityFundingAccountId;
        this.ibanPrefix = ibanPrefix;
    }

    public UUID feeRevenueAccountId() {
        return feeRevenueAccountId;
    }

    public UUID fxLiquidityAccountId() {
        return fxLiquidityAccountId;
    }

    public UUID equityFundingAccountId() {
        return equityFundingAccountId;
    }

    public String ibanPrefix() {
        return ibanPrefix;
    }

    public static Currency parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_CURRENCY", "Currency is required");
        }
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "USD" -> USD;
            case "EUR" -> EUR;
            case "GBP" -> GBP;
            case "TRY" -> TRY;
            default -> throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_CURRENCY",
                    "Unsupported currency: " + raw + ". Supported: USD, EUR, GBP, TRY"
            );
        };
    }

    public static Currency parseOrDefault(String raw, Currency fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "USD" -> USD;
            case "EUR" -> EUR;
            case "GBP" -> GBP;
            case "TRY" -> TRY;
            default -> fallback;
        };
    }
}
