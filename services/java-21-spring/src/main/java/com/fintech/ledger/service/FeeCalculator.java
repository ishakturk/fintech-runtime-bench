package com.fintech.ledger.service;

import com.fintech.ledger.model.Currency;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;

@Service
public class FeeCalculator {

    private static final BigDecimal TIER1_MAX = new BigDecimal("100.00");
    private static final BigDecimal TIER2_MAX = new BigDecimal("10000.00");
    private static final BigDecimal DOMESTIC_FLAT_MIN = new BigDecimal("0.50");
    private static final BigDecimal DOMESTIC_MAX_CAP = new BigDecimal("50.00");
    private static final BigDecimal DOMESTIC_TIER2_RATE = new BigDecimal("0.0025");
    private static final BigDecimal DOMESTIC_TIER3_RATE = new BigDecimal("0.0010");

    private static final BigDecimal FX_RATE = new BigDecimal("0.0065");
    private static final BigDecimal FX_MIN = new BigDecimal("1.00");
    private static final BigDecimal FX_MAX = new BigDecimal("100.00");

    public BigDecimal calculateFee(BigDecimal amount, Currency sourceCurrency, Currency targetCurrency) {
        if (sourceCurrency == targetCurrency) {
            return calculateDomesticFee(amount);
        }
        return calculateCrossCurrencyFee(amount);
    }

    private BigDecimal calculateDomesticFee(BigDecimal amount) {
        if (amount.compareTo(TIER1_MAX) <= 0) {
            return DOMESTIC_FLAT_MIN;
        }
        if (amount.compareTo(TIER2_MAX) <= 0) {
            BigDecimal computed = MoneyFormat.scaleMoney(amount.multiply(DOMESTIC_TIER2_RATE));
            return computed.compareTo(DOMESTIC_FLAT_MIN) < 0 ? DOMESTIC_FLAT_MIN : computed;
        }
        BigDecimal computed = MoneyFormat.scaleMoney(amount.multiply(DOMESTIC_TIER3_RATE));
        return computed.compareTo(DOMESTIC_MAX_CAP) > 0 ? DOMESTIC_MAX_CAP : computed;
    }

    private BigDecimal calculateCrossCurrencyFee(BigDecimal amount) {
        BigDecimal computed = MoneyFormat.scaleMoney(amount.multiply(FX_RATE));
        if (computed.compareTo(FX_MIN) < 0) {
            return FX_MIN;
        }
        if (computed.compareTo(FX_MAX) > 0) {
            return FX_MAX;
        }
        return computed;
    }
}
