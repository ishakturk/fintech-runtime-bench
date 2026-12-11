package com.fintech.ledger.service;

import com.fintech.ledger.domain.Currency;
import com.fintech.ledger.domain.MoneyUtil;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;

@Service
public class FeeCalculator {

    private static final BigDecimal TIER1_LIMIT = new BigDecimal("100.00");
    private static final BigDecimal TIER2_LIMIT = new BigDecimal("10000.00");
    private static final BigDecimal DOMESTIC_FLAT_MIN = new BigDecimal("0.50");
    private static final BigDecimal DOMESTIC_TIER2_RATE = new BigDecimal("0.0025");
    private static final BigDecimal DOMESTIC_TIER3_RATE = new BigDecimal("0.0010");
    private static final BigDecimal DOMESTIC_TIER3_CAP = new BigDecimal("50.00");

    private static final BigDecimal FX_RATE = new BigDecimal("0.0065");
    private static final BigDecimal FX_MIN_FEE = new BigDecimal("1.00");
    private static final BigDecimal FX_MAX_FEE = new BigDecimal("100.00");

    public BigDecimal calculateFee(BigDecimal amount, Currency sourceCurrency, Currency targetCurrency) {
        if (sourceCurrency == targetCurrency) {
            if (amount.compareTo(TIER1_LIMIT) <= 0) {
                return DOMESTIC_FLAT_MIN;
            }
            if (amount.compareTo(TIER2_LIMIT) <= 0) {
                BigDecimal pct = MoneyUtil.scaleMoney(amount.multiply(DOMESTIC_TIER2_RATE));
                return pct.max(DOMESTIC_FLAT_MIN);
            }
            BigDecimal pct = MoneyUtil.scaleMoney(amount.multiply(DOMESTIC_TIER3_RATE));
            return pct.min(DOMESTIC_TIER3_CAP);
        }

        BigDecimal rawFxFee = MoneyUtil.scaleMoney(amount.multiply(FX_RATE));
        return rawFxFee.max(FX_MIN_FEE).min(FX_MAX_FEE);
    }
}
