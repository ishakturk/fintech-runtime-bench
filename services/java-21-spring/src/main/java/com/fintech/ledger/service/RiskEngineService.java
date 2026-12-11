package com.fintech.ledger.service;

import com.fintech.ledger.config.AppProperties;
import com.fintech.ledger.model.AccountRow;
import com.fintech.ledger.model.Currency;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Duration;

@Service
public class RiskEngineService {

    private static final Logger log = LoggerFactory.getLogger(RiskEngineService.class);
    private static final BigDecimal HIGH_AMOUNT_TRY = new BigDecimal("1500000.00");
    private static final BigDecimal HIGH_AMOUNT_OTHER = new BigDecimal("50000.00");
    private static final Duration VELOCITY_WINDOW = Duration.ofSeconds(60);

    public enum RiskDecision {
        APPROVE,
        REVIEW,
        BLOCK
    }

    public record RiskEvaluation(
            int riskScore,
            RiskDecision decision,
            String reason
    ) {}

    private final SanctionsService sanctionsService;
    private final StringRedisTemplate redisTemplate;
    private final AppProperties properties;

    public RiskEngineService(
            SanctionsService sanctionsService,
            StringRedisTemplate redisTemplate,
            AppProperties properties
    ) {
        this.sanctionsService = sanctionsService;
        this.redisTemplate = redisTemplate;
        this.properties = properties;
    }

    public RiskEvaluation evaluate(
            AccountRow fromAccount,
            AccountRow toAccount,
            BigDecimal amount,
            String counterpartyName
    ) {
        int matchedWeight = sanctionsService.screen(
                fromAccount.ownerName(),
                toAccount.ownerName(),
                counterpartyName,
                fromAccount.iban(),
                toAccount.iban()
        );

        int sanctionsScore;
        if (matchedWeight >= 90) {
            sanctionsScore = 100;
        } else if (matchedWeight >= 50) {
            sanctionsScore = 60;
        } else {
            sanctionsScore = 0;
        }

        int velocityScore = 0;
        long velocityCount = incrementVelocity(fromAccount.id().toString());
        if (velocityCount > properties.riskVelocityLimit()) {
            velocityScore = 35;
        }

        Currency sourceCurrency = fromAccount.currency();
        Currency targetCurrency = toAccount.currency();

        boolean highAmount = (sourceCurrency == Currency.TRY && amount.compareTo(HIGH_AMOUNT_TRY) >= 0)
                || (sourceCurrency != Currency.TRY && amount.compareTo(HIGH_AMOUNT_OTHER) >= 0);
        int amountScore = highAmount ? 25 : 0;

        int crossBorderScore = (sourceCurrency != targetCurrency) ? 10 : 0;

        int riskScore = Math.min(100, sanctionsScore + velocityScore + amountScore + crossBorderScore);

        if (riskScore >= 80) {
            return new RiskEvaluation(riskScore, RiskDecision.BLOCK, "Blocked by real-time sanctions/risk engine");
        }
        if (riskScore >= 50) {
            return new RiskEvaluation(riskScore, RiskDecision.REVIEW, "Flagged for compliance review");
        }
        return new RiskEvaluation(riskScore, RiskDecision.APPROVE, null);
    }

    private long incrementVelocity(String fromAccountId) {
        String key = "vel:" + fromAccountId;
        try {
            Long count = redisTemplate.opsForValue().increment(key);
            if (count != null && count == 1L) {
                redisTemplate.expire(key, VELOCITY_WINDOW);
            }
            return count != null ? count : 0L;
        } catch (Exception ex) {
            log.warn("Redis velocity increment failed for {}: {}", key, ex.getMessage());
            return 0L;
        }
    }
}
