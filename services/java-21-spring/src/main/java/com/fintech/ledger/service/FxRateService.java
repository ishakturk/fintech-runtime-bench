package com.fintech.ledger.service;

import com.fintech.ledger.exception.ApiException;
import com.fintech.ledger.model.Currency;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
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
            return MoneyFormat.ONE_FX;
        }

        String cacheKey = "fx:" + source.name() + ":" + target.name();
        try {
            String cached = redisTemplate.opsForValue().get(cacheKey);
            if (cached != null && !cached.isBlank()) {
                return MoneyFormat.scaleFxRate(new BigDecimal(cached.trim()));
            }
        } catch (Exception ex) {
            log.warn("Redis read failed for FX key {}, falling back to DB: {}", cacheKey, ex.getMessage());
        }

        BigDecimal rate;
        try {
            rate = jdbcTemplate.queryForObject(
                    "SELECT rate FROM fx_rates WHERE source_currency = ? AND target_currency = ?",
                    BigDecimal.class,
                    source.name(),
                    target.name()
            );
        } catch (EmptyResultDataAccessException ex) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "FX_RATE_NOT_FOUND",
                    "No FX rate configured for " + source + " -> " + target
            );
        }

        if (rate == null) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "FX_RATE_NOT_FOUND",
                    "No FX rate configured for " + source + " -> " + target
            );
        }

        BigDecimal scaled = MoneyFormat.scaleFxRate(rate);
        try {
            redisTemplate.opsForValue().set(cacheKey, scaled.toPlainString(), FX_CACHE_TTL);
        } catch (Exception ex) {
            log.warn("Redis write failed for FX key {}: {}", cacheKey, ex.getMessage());
        }
        return scaled;
    }
}
