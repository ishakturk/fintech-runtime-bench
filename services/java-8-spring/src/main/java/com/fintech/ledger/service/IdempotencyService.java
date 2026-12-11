package com.fintech.ledger.service;

import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.ledger.dto.CachedIdempotencyResult;

@Service
public class IdempotencyService {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyService.class);
    private static final Duration IDEM_TTL = Duration.ofSeconds(3600);

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public IdempotencyService(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    public CachedIdempotencyResult get(String idempotencyKey) {
        String redisKey = "idem:" + idempotencyKey;
        try {
            String raw = redisTemplate.opsForValue().get(redisKey);
            if (raw == null || raw.isEmpty()) {
                return null;
            }
            return objectMapper.readValue(raw, CachedIdempotencyResult.class);
        } catch (Exception ex) {
            log.warn("Failed to read idempotency cache for {}: {}", redisKey, ex.getMessage());
            return null;
        }
    }

    public void put(String idempotencyKey, int status, String body) {
        String redisKey = "idem:" + idempotencyKey;
        try {
            String serialized = objectMapper.writeValueAsString(new CachedIdempotencyResult(status, body));
            redisTemplate.opsForValue().set(redisKey, serialized, IDEM_TTL);
        } catch (Exception ex) {
            log.warn("Failed to write idempotency cache for {}: {}", redisKey, ex.getMessage());
        }
    }
}
