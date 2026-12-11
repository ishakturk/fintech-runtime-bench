package com.fintech.ledger.service;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import com.fintech.ledger.config.AppProperties;
import com.fintech.ledger.model.Account;
import com.fintech.ledger.model.Currency;

@Service
public class RiskScoringService {

    private static final Logger log = LoggerFactory.getLogger(RiskScoringService.class);
    private static final Duration VELOCITY_TTL = Duration.ofSeconds(60);
    private static final BigDecimal TRY_HIGH_AMOUNT = new BigDecimal("1500000.00");
    private static final BigDecimal DEFAULT_HIGH_AMOUNT = new BigDecimal("50000.00");

    private final SanctionsService sanctionsService;
    private final StringRedisTemplate redisTemplate;
    private final AppProperties properties;

    public RiskScoringService(
            SanctionsService sanctionsService,
            StringRedisTemplate redisTemplate,
            AppProperties properties) {
        this.sanctionsService = sanctionsService;
        this.redisTemplate = redisTemplate;
        this.properties = properties;
    }

    public RiskResult evaluate(
            Account fromAccount,
            Account toAccount,
            BigDecimal amount,
            String counterpartyName) {
        int matchedWeight = sanctionsService.maxRiskWeight(
                fromAccount.getOwnerName(),
                toAccount.getOwnerName(),
                counterpartyName,
                fromAccount.getIban(),
                toAccount.getIban()
        );

        int sanctionsScore;
        if (matchedWeight >= 90) {
            sanctionsScore = 100;
        } else if (matchedWeight >= 50) {
            sanctionsScore = 60;
        } else {
            sanctionsScore = 0;
        }

        int velocityScore = checkVelocity(fromAccount.getId()) > properties.getRiskVelocityLimit() ? 35 : 0;

        int amountScore = 0;
        if (fromAccount.getCurrency() == Currency.TRY) {
            if (amount.compareTo(TRY_HIGH_AMOUNT) >= 0) {
                amountScore = 25;
            }
        } else if (amount.compareTo(DEFAULT_HIGH_AMOUNT) >= 0) {
            amountScore = 25;
        }

        int crossBorderScore = fromAccount.getCurrency() != toAccount.getCurrency() ? 10 : 0;

        int totalScore = Math.min(100, sanctionsScore + velocityScore + amountScore + crossBorderScore);

        String decision;
        if (totalScore >= 80) {
            decision = "BLOCK";
        } else if (totalScore >= 50) {
            decision = "REVIEW";
        } else {
            decision = "APPROVE";
        }

        return new RiskResult(totalScore, decision);
    }

    private long checkVelocity(UUID fromAccountId) {
        String key = "vel:" + fromAccountId.toString();
        try {
            Long count = redisTemplate.opsForValue().increment(key);
            if (count == null) {
                return 0L;
            }
            if (count.longValue() == 1L) {
                redisTemplate.expire(key, VELOCITY_TTL);
            }
            return count.longValue();
        } catch (Exception ex) {
            log.warn("Redis velocity increment failed for {}: {}", key, ex.getMessage());
            return 0L;
        }
    }

    public static final class RiskResult {
        private final int score;
        private final String decision;

        public RiskResult(int score, String decision) {
            this.score = score;
            this.decision = decision;
        }

        public int getScore() {
            return score;
        }

        public String getDecision() {
            return decision;
        }
    }
}
