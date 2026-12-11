package com.fintech.ledger.domain;

import java.util.UUID;

public final class SystemAccounts {

    private static final UUID FEE_USD = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID FEE_EUR = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final UUID FEE_GBP = UUID.fromString("00000000-0000-0000-0000-000000000003");
    private static final UUID FEE_TRY = UUID.fromString("00000000-0000-0000-0000-000000000004");

    private static final UUID FX_USD = UUID.fromString("00000000-0000-0000-0000-000000000011");
    private static final UUID FX_EUR = UUID.fromString("00000000-0000-0000-0000-000000000012");
    private static final UUID FX_GBP = UUID.fromString("00000000-0000-0000-0000-000000000013");
    private static final UUID FX_TRY = UUID.fromString("00000000-0000-0000-0000-000000000014");

    private static final UUID EQUITY_USD = UUID.fromString("00000000-0000-0000-0000-000000000021");
    private static final UUID EQUITY_EUR = UUID.fromString("00000000-0000-0000-0000-000000000022");
    private static final UUID EQUITY_GBP = UUID.fromString("00000000-0000-0000-0000-000000000023");
    private static final UUID EQUITY_TRY = UUID.fromString("00000000-0000-0000-0000-000000000024");

    private SystemAccounts() {
    }

    public static UUID feeRevenue(Currency currency) {
        return switch (currency) {
            case USD -> FEE_USD;
            case EUR -> FEE_EUR;
            case GBP -> FEE_GBP;
            case TRY -> FEE_TRY;
        };
    }

    public static UUID fxLiquidity(Currency currency) {
        return switch (currency) {
            case USD -> FX_USD;
            case EUR -> FX_EUR;
            case GBP -> FX_GBP;
            case TRY -> FX_TRY;
        };
    }

    public static UUID equityFunding(Currency currency) {
        return switch (currency) {
            case USD -> EQUITY_USD;
            case EUR -> EQUITY_EUR;
            case GBP -> EQUITY_GBP;
            case TRY -> EQUITY_TRY;
        };
    }
}
