package com.fintech.ledger.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.regex.Pattern;

public final class MoneyUtil {

    public static final int MONEY_SCALE = 2;
    public static final int FX_SCALE = 6;
    public static final RoundingMode ROUNDING = RoundingMode.HALF_EVEN;
    public static final BigDecimal ZERO = BigDecimal.ZERO.setScale(MONEY_SCALE, ROUNDING);
    public static final BigDecimal ONE_FX = BigDecimal.ONE.setScale(FX_SCALE, ROUNDING);

    private static final Pattern AMOUNT_PATTERN = Pattern.compile("^\\d+(\\.\\d{1,2})?$");

    private MoneyUtil() {
    }

    public static BigDecimal parseMoney(String raw, String fieldName) {
        if (raw == null || !AMOUNT_PATTERN.matcher(raw.trim()).matches()) {
            throw new IllegalArgumentException(
                    "Invalid " + fieldName + ": must be a non-negative decimal with up to 2 decimal places");
        }
        return new BigDecimal(raw.trim()).setScale(MONEY_SCALE, ROUNDING);
    }

    public static BigDecimal parsePositiveMoney(String raw, String fieldName) {
        BigDecimal value = parseMoney(raw, fieldName);
        if (value.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException(fieldName + " must be greater than 0.00");
        }
        return value;
    }

    public static BigDecimal scaleMoney(BigDecimal value) {
        return value.setScale(MONEY_SCALE, ROUNDING);
    }

    public static BigDecimal scaleFx(BigDecimal value) {
        return value.setScale(FX_SCALE, ROUNDING);
    }

    public static String formatMoney(BigDecimal value) {
        return value.setScale(MONEY_SCALE, ROUNDING).toPlainString();
    }

    public static String formatFx(BigDecimal value) {
        return value.setScale(FX_SCALE, ROUNDING).toPlainString();
    }
}
