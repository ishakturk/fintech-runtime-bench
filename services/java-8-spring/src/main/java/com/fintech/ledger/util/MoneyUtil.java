package com.fintech.ledger.util;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.UUID;
import java.util.regex.Pattern;

import com.fintech.ledger.model.Currency;

public final class MoneyUtil {

    public static final RoundingMode ROUNDING_MODE = RoundingMode.HALF_EVEN;
    public static final int AMOUNT_SCALE = 2;
    public static final int RATE_SCALE = 6;

    public static final BigDecimal ZERO = new BigDecimal("0.00");
    public static final BigDecimal ONE_RATE = new BigDecimal("1.000000");

    private static final BigDecimal DOMESTIC_TIER1_MAX = new BigDecimal("100.00");
    private static final BigDecimal DOMESTIC_TIER2_MAX = new BigDecimal("10000.00");
    private static final BigDecimal DOMESTIC_MIN_FEE = new BigDecimal("0.50");
    private static final BigDecimal DOMESTIC_TIER2_RATE = new BigDecimal("0.0025");
    private static final BigDecimal DOMESTIC_TIER3_RATE = new BigDecimal("0.0010");
    private static final BigDecimal DOMESTIC_MAX_FEE = new BigDecimal("50.00");

    private static final BigDecimal FX_FEE_RATE = new BigDecimal("0.0065");
    private static final BigDecimal FX_MIN_FEE = new BigDecimal("1.00");
    private static final BigDecimal FX_MAX_FEE = new BigDecimal("100.00");

    private static final Pattern AMOUNT_PATTERN = Pattern.compile("^\\d+(\\.\\d{1,2})?$");

    private MoneyUtil() {
    }

    public static BigDecimal parseAmount(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (!AMOUNT_PATTERN.matcher(trimmed).matches()) {
            return null;
        }
        return new BigDecimal(trimmed).setScale(AMOUNT_SCALE, ROUNDING_MODE);
    }

    public static BigDecimal scaleAmount(BigDecimal value) {
        return value.setScale(AMOUNT_SCALE, ROUNDING_MODE);
    }

    public static BigDecimal scaleRate(BigDecimal value) {
        return value.setScale(RATE_SCALE, ROUNDING_MODE);
    }

    public static String formatAmount(BigDecimal value) {
        return value.setScale(AMOUNT_SCALE, ROUNDING_MODE).toPlainString();
    }

    public static String formatRate(BigDecimal value) {
        return value.setScale(RATE_SCALE, ROUNDING_MODE).toPlainString();
    }

    public static String formatTimestamp(OffsetDateTime ts) {
        if (ts == null) {
            return null;
        }
        return ts.withOffsetSameInstant(ZoneOffset.UTC).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }

    /**
     * Tiered fee calculation using exact BigDecimal arithmetic and RoundingMode.HALF_EVEN.
     *
     * Domestic (source == target):
     * - amount <= 100.00: flat 0.50
     * - 100.00 < amount <= 10000.00: max(0.50, round_half_even(amount * 0.0025, 2))
     * - amount > 10000.00: min(50.00, round_half_even(amount * 0.0010, 2))
     *
     * Cross-Currency FX (source != target):
     * - clamp(round_half_even(amount * 0.0065, 2), min=1.00, max=100.00)
     */
    public static BigDecimal calculateFee(BigDecimal amount, Currency sourceCurrency, Currency targetCurrency) {
        if (sourceCurrency == targetCurrency) {
            if (amount.compareTo(DOMESTIC_TIER1_MAX) <= 0) {
                return DOMESTIC_MIN_FEE;
            }
            if (amount.compareTo(DOMESTIC_TIER2_MAX) <= 0) {
                BigDecimal computed = amount.multiply(DOMESTIC_TIER2_RATE).setScale(AMOUNT_SCALE, ROUNDING_MODE);
                return computed.compareTo(DOMESTIC_MIN_FEE) < 0 ? DOMESTIC_MIN_FEE : computed;
            }
            BigDecimal computed = amount.multiply(DOMESTIC_TIER3_RATE).setScale(AMOUNT_SCALE, ROUNDING_MODE);
            return computed.compareTo(DOMESTIC_MAX_FEE) > 0 ? DOMESTIC_MAX_FEE : computed;
        }

        BigDecimal fxFee = amount.multiply(FX_FEE_RATE).setScale(AMOUNT_SCALE, ROUNDING_MODE);
        if (fxFee.compareTo(FX_MIN_FEE) < 0) {
            return FX_MIN_FEE;
        }
        if (fxFee.compareTo(FX_MAX_FEE) > 0) {
            return FX_MAX_FEE;
        }
        return fxFee;
    }

    public static BigDecimal convertFx(BigDecimal amount, BigDecimal rate) {
        return amount.multiply(rate).setScale(AMOUNT_SCALE, ROUNDING_MODE);
    }

    /**
     * Generates a unique IBAN (24 chars) prefixed with a non-sanctioned country code derived from currency.
     */
    public static String generateIban(Currency currency, UUID accountId) {
        String compact = accountId.toString().replace("-", "").toUpperCase();
        return currency.getIbanCountryPrefix() + "00" + compact.substring(0, 20);
    }
}
