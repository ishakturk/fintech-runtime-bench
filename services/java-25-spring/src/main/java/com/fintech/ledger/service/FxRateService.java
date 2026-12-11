package com.fintech.ledger.service;

import com.fintech.ledger.domain.Currency;
import com.fintech.ledger.domain.MoneyUtil;
import com.fintech.ledger.exception.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Duration;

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
            return MoneyUtil.ONE_FX;
        }

        String key = "fx:" + source.name() + ":" + target.name();
        try {
            String cached = redisTemplate.opsForValue().get(key);
            if (cached != null && !cached.isBlank()) {
                return MoneyUtil.scaleFx(new BigDecimal(cached.trim()));
            }
        } catch (Exception ex) {
            log.warn("Redis FX cache lookup failed for {}, falling back to PostgreSQL: {}", key, ex.getMessage());
        }

        BigDecimal rate;
        try {
            BigDecimal dbRate = jdbcTemplate.queryForObject(
                    "SELECT rate FROM fx_rates WHERE source_currency = ? AND target_currency = ?",
                    BigDecimal.class,
                    source.name(),
                    target.name()
            );
            if (dbRate == null) {
                throw ApiException.badRequest("FX_RATE_NOT_FOUND",
                        "No FX rate configured for " + source + " -> " + target);
            }
            rate = MoneyUtil.scaleFx(dbRate);
        } catch (EmptyResultDataAccessException ex) {
            throw ApiException.badRequest("FX_RATE_NOT_FOUND",
                    "No FX rate configured for " + source + " -> " + target);
        }

        try {
            redisTemplate.opsForValue().set(key, MoneyUtil.formatFx(rate), FX_CACHE_TTL);
        } catch (Exception ex) {
            log.warn("Failed to cache FX rate for {}: {}", key, ex.getMessage());
        }

        return rate;
    }
}
