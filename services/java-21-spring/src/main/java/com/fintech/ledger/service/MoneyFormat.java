package com.fintech.ledger.service;

import com.fintech.ledger.exception.ApiException;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.regex.Pattern;

public final class MoneyFormat {

    public static final int MONEY_SCALE = 2;
    public static final int FX_SCALE = 6;
    public static final RoundingMode ROUNDING_MODE = RoundingMode.HALF_EVEN;
    public static final BigDecimal ZERO = BigDecimal.ZERO.setScale(MONEY_SCALE, ROUNDING_MODE);
    public static final BigDecimal ONE_FX = BigDecimal.ONE.setScale(FX_SCALE, ROUNDING_MODE);

    private static final Pattern MONEY_PATTERN = Pattern.compile("^\\d+(\\.\\d{1,2})?$");

    private MoneyFormat() {}

    public static BigDecimal parseNonNegativeMoney(String raw, String fieldName) {
        if (raw == null || raw.isBlank() || !MONEY_PATTERN.matcher(raw.trim()).matches()) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_AMOUNT",
                    fieldName + " must be a non-negative decimal string with up to 2 decimal places"
            );
        }
        return new BigDecimal(raw.trim()).setScale(MONEY_SCALE, ROUNDING_MODE);
    }

    public static BigDecimal parsePositiveMoney(String raw, String fieldName) {
        BigDecimal value = parseNonNegativeMoney(raw, fieldName);
        if (value.compareTo(BigDecimal.ZERO) <= 0) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_AMOUNT",
                    fieldName + " must be greater than 0.00"
            );
        }
        return value;
    }

    public static BigDecimal scaleMoney(BigDecimal value) {
        return value.setScale(MONEY_SCALE, ROUNDING_MODE);
    }

    public static BigDecimal scaleFxRate(BigDecimal value) {
        return value.setScale(FX_SCALE, ROUNDING_MODE);
    }

    public static String formatMoney(BigDecimal value) {
        return value.setScale(MONEY_SCALE, ROUNDING_MODE).toPlainString();
    }

    public static String formatFxRate(BigDecimal value) {
        return value.setScale(FX_SCALE, ROUNDING_MODE).toPlainString();
    }
}
