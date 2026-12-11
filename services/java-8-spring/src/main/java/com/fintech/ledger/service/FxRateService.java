package com.fintech.ledger.service;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.fintech.ledger.exception.ApiException;
import com.fintech.ledger.model.Currency;
import com.fintech.ledger.util.MoneyUtil;

@Service
public class FxRateService {

    private static final Logger log = LoggerFactory.getLogger(FxRateService.class);
    private static final Duration FX_CACHE_TTL = Duration.ofSeconds(60);

    private final StringRedisTemplate redisTemplate;
    private final JdbcTemplate jdbcTemplate;

    public FxRateService(StringRedisTemplate redisTemplate, JdbcTemplate jdbcTemplate) {
        this.redisTemplate = redisTemplate;
        this.jdbcTemplate = jdbcTemplate;
    }

    public BigDecimal getRate(Currency source, Currency target) {
        if (source == target) {
            return MoneyUtil.ONE_RATE;
        }

        String cacheKey = "fx:" + source.name() + ":" + target.name();
        try {
            String cached = redisTemplate.opsForValue().get(cacheKey);
            if (cached != null && !cached.trim().isEmpty()) {
                return MoneyUtil.scaleRate(new BigDecimal(cached.trim()));
            }
        } catch (Exception ex) {
            log.warn("Redis FX cache lookup failed for {}: {}", cacheKey, ex.getMessage());
        }

        List<BigDecimal> rates = jdbcTemplate.query(
                "SELECT rate FROM fx_rates WHERE source_currency = ? AND target_currency = ?",
                (rs, rowNum) -> rs.getBigDecimal("rate"),
                source.name(),
                target.name()
        );
        if (rates.isEmpty() || rates.get(0) == null) {
            throw new ApiException(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "FX_RATE_NOT_FOUND",
                    "No FX rate configured for " + source + " -> " + target
            );
        }

        BigDecimal rate = MoneyUtil.scaleRate(rates.get(0));
        try {
            redisTemplate.opsForValue().set(cacheKey, MoneyUtil.formatRate(rate), FX_CACHE_TTL);
        } catch (Exception ex) {
            log.warn("Redis FX cache write failed for {}: {}", cacheKey, ex.getMessage());
        }
        return rate;
    }
}
