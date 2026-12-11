package com.fintech.ledger.service;

import com.fintech.ledger.config.AppProperties;
import com.fintech.ledger.domain.AccountRecord;
import com.fintech.ledger.domain.Currency;
import com.fintech.ledger.domain.RiskDecision;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Duration;

@Service
public class RiskScoringService {

    private static final Logger log = LoggerFactory.getLogger(RiskScoringService.class);
    private static final Duration VELOCITY_TTL = Duration.ofSeconds(60);
    private static final BigDecimal HIGH_AMOUNT_TRY = new BigDecimal("1500000.00");
    private static final BigDecimal HIGH_AMOUNT_OTHER = new BigDecimal("50000.00");

    private final SanctionsService sanctionsService;
    private final StringRedisTemplate redisTemplate;
    private final long velocityLimit;

    public RiskScoringService(
            SanctionsService sanctionsService,
            StringRedisTemplate redisTemplate,
            AppProperties properties
    ) {
        this.sanctionsService = sanctionsService;
        this.redisTemplate = redisTemplate;
        this.velocityLimit = properties.riskVelocityLimit();
    }

    public RiskAssessment evaluate(
            AccountRecord fromAccount,
            AccountRecord toAccount,
            String counterpartyName,
            BigDecimal amount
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
        String velocityKey = "vel:" + fromAccount.id();
        try {
            Long count = redisTemplate.opsForValue().increment(velocityKey);
            if (count != null) {
                if (count == 1L) {
                    redisTemplate.expire(velocityKey, VELOCITY_TTL);
                }
                if (count > velocityLimit) {
                    velocityScore = 35;
                }
            }
        } catch (Exception ex) {
            log.warn("Redis velocity check failed for {}: {}", velocityKey, ex.getMessage());
        }

        int amountScore = 0;
        Currency sourceCurrency = fromAccount.currency();
        if ((sourceCurrency == Currency.TRY && amount.compareTo(HIGH_AMOUNT_TRY) >= 0)
                || (sourceCurrency != Currency.TRY && amount.compareTo(HIGH_AMOUNT_OTHER) >= 0)) {
            amountScore = 25;
        }

        int crossBorderScore = (sourceCurrency != toAccount.currency()) ? 10 : 0;

        int riskScore = Math.min(100, sanctionsScore + velocityScore + amountScore + crossBorderScore);

        RiskDecision decision;
        if (riskScore >= 80) {
            decision = RiskDecision.BLOCK;
        } else if (riskScore >= 50) {
            decision = RiskDecision.REVIEW;
        } else {
            decision = RiskDecision.APPROVE;
        }

        return new RiskAssessment(riskScore, decision);
    }

    public record RiskAssessment(int score, RiskDecision decision) {
    }
}
