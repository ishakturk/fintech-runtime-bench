package com.fintech.ledger.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.ledger.dto.CreateTransferRequest;
import com.fintech.ledger.dto.TransferResponse;
import com.fintech.ledger.exception.ApiException;
import com.fintech.ledger.model.AccountRow;
import com.fintech.ledger.model.Currency;
import com.fintech.ledger.service.RiskEngineService.RiskDecision;
import com.fintech.ledger.service.RiskEngineService.RiskEvaluation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

@Service
public class TransferService {

    private static final Logger log = LoggerFactory.getLogger(TransferService.class);
    private static final Duration IDEMPOTENCY_TTL = Duration.ofSeconds(3600);
    private static final String PG_UNIQUE_VIOLATION = "23505";

    public record TransferExecutionResult(
            int httpStatus,
            String jsonBody,
            boolean replayed
    ) {}

    private record StoredIdempotencyRow(
            int responseStatus,
            String responseBody
    ) {}

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final StringRedisTemplate redisTemplate;
    private final FxRateService fxRateService;
    private final FeeCalculator feeCalculator;
    private final RiskEngineService riskEngineService;
    private final ObjectMapper objectMapper;

    public TransferService(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            StringRedisTemplate redisTemplate,
            FxRateService fxRateService,
            FeeCalculator feeCalculator,
            RiskEngineService riskEngineService,
            ObjectMapper objectMapper
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.redisTemplate = redisTemplate;
        this.fxRateService = fxRateService;
        this.feeCalculator = feeCalculator;
        this.riskEngineService = riskEngineService;
        this.objectMapper = objectMapper;
    }

    public TransferExecutionResult executeTransfer(String rawIdempotencyKey, CreateTransferRequest request) {
        if (rawIdempotencyKey == null || rawIdempotencyKey.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "MISSING_IDEMPOTENCY_KEY", "Idempotency-Key header is required");
        }
        String idempotencyKey = rawIdempotencyKey.trim();
        if (idempotencyKey.length() > 128) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_IDEMPOTENCY_KEY", "Idempotency-Key must be <= 128 characters");
        }
        if (request == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Request body is required");
        }

        UUID fromAccountId = parseUuid(request.fromAccountId(), "from_account_id");
        UUID toAccountId = parseUuid(request.toAccountId(), "to_account_id");
        if (fromAccountId.equals(toAccountId)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "SELF_TRANSFER", "from_account_id and to_account_id must be different");
        }

        BigDecimal amount = MoneyFormat.parsePositiveMoney(request.amount(), "amount");

        String counterpartyName = request.counterpartyName() != null ? request.counterpartyName().trim() : null;
        if (counterpartyName != null && counterpartyName.isEmpty()) {
            counterpartyName = null;
        }
        if (counterpartyName != null && counterpartyName.length() > 160) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_COUNTERPARTY", "counterparty_name must be <= 160 characters");
        }

        String description = request.description() != null ? request.description().trim() : null;
        if (description != null && description.isEmpty()) {
            description = null;
        }
        if (description != null && description.length() > 255) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_DESCRIPTION", "description must be <= 255 characters");
        }

        // Fast path: check Redis idempotency cache before touching PostgreSQL
        TransferExecutionResult cached = getCachedIdempotency(idempotencyKey);
        if (cached != null) {
            return cached;
        }

        final String finalCounterpartyName = counterpartyName;
        final String finalDescription = description;

        try {
            TransferExecutionResult result = transactionTemplate.execute(status ->
                    executeInsideTransaction(idempotencyKey, fromAccountId, toAccountId, amount, finalCounterpartyName, finalDescription)
            );
            if (result == null) {
                throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "TRANSFER_ERROR", "Unexpected empty transfer result");
            }
            cacheIdempotency(idempotencyKey, result.httpStatus(), result.jsonBody());
            return result;
        } catch (DataIntegrityViolationException ex) {
            if (isUniqueViolation(ex)) {
                return recoverReplayedTransfer(idempotencyKey);
            }
            throw ex;
        }
    }

    private TransferExecutionResult executeInsideTransaction(
            String idempotencyKey,
            UUID fromAccountId,
            UUID toAccountId,
            BigDecimal amount,
            String counterpartyName,
            String description
    ) {
        // Lock both customer accounts in deterministic sorted UUID order to prevent deadlocks
        List<AccountRow> lockedAccounts = jdbcTemplate.query(
                """
                SELECT id, owner_name, iban, currency, account_type, balance, risk_tier, created_at
                FROM accounts
                WHERE id IN (?, ?) AND account_type = 'CUSTOMER'
                ORDER BY id ASC
                FOR UPDATE
                """,
                AccountService.ACCOUNT_ROW_MAPPER,
                fromAccountId,
                toAccountId
        );

        if (lockedAccounts.size() < 2) {
            throw new ApiException(HttpStatus.NOT_FOUND, "ACCOUNT_NOT_FOUND", "One or both customer accounts were not found");
        }

        // Check if an identical concurrent request just committed while we waited on row locks
        StoredIdempotencyRow existing = findExistingTransferByKey(idempotencyKey);
        if (existing != null) {
            return new TransferExecutionResult(existing.responseStatus(), existing.responseBody(), true);
        }

        AccountRow fromAccount = lockedAccounts.get(0).id().equals(fromAccountId)
                ? lockedAccounts.get(0)
                : lockedAccounts.get(1);
        AccountRow toAccount = lockedAccounts.get(0).id().equals(toAccountId)
                ? lockedAccounts.get(0)
                : lockedAccounts.get(1);

        Currency sourceCurrency = fromAccount.currency();
        Currency targetCurrency = toAccount.currency();

        BigDecimal fxRate = fxRateService.getRate(sourceCurrency, targetCurrency);
        BigDecimal fee = feeCalculator.calculateFee(amount, sourceCurrency, targetCurrency);
        BigDecimal targetAmount = (sourceCurrency == targetCurrency)
                ? amount
                : MoneyFormat.scaleMoney(amount.multiply(fxRate));

        if (targetAmount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_TARGET_AMOUNT", "Converted target_amount must be > 0.00");
        }

        RiskEvaluation risk = riskEngineService.evaluate(fromAccount, toAccount, amount, counterpartyName);

        UUID transferId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);

        if (risk.decision() == RiskDecision.BLOCK) {
            TransferResponse response = new TransferResponse(
                    transferId.toString(),
                    idempotencyKey,
                    fromAccountId.toString(),
                    toAccountId.toString(),
                    sourceCurrency.name(),
                    targetCurrency.name(),
                    MoneyFormat.formatMoney(amount),
                    MoneyFormat.formatMoney(fee),
                    MoneyFormat.formatFxRate(fxRate),
                    MoneyFormat.formatMoney(targetAmount),
                    "BLOCKED",
                    risk.riskScore(),
                    RiskDecision.BLOCK.name(),
                    risk.reason(),
                    AccountService.formatTimestamp(now)
            );
            String jsonBody = serializeJson(response);

            insertTransferRow(
                    transferId, idempotencyKey, fromAccountId, toAccountId,
                    sourceCurrency, targetCurrency, amount, fee, fxRate, targetAmount,
                    "BLOCKED", risk.riskScore(), RiskDecision.BLOCK.name(),
                    counterpartyName, description, HttpStatus.UNPROCESSABLE_ENTITY.value(), jsonBody, now
            );

            insertOutboxEvent(transferId, "payments.flagged", "TransferBlocked", jsonBody, now);

            return new TransferExecutionResult(HttpStatus.UNPROCESSABLE_ENTITY.value(), jsonBody, false);
        }

        // Check sufficient funds for principal + fee
        BigDecimal totalDebit = MoneyFormat.scaleMoney(amount.add(fee));
        if (fromAccount.balance().compareTo(totalDebit) < 0) {
            throw new ApiException(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "INSUFFICIENT_FUNDS",
                    "Insufficient balance: required " + MoneyFormat.formatMoney(totalDebit)
                            + " " + sourceCurrency.name()
                            + ", available " + MoneyFormat.formatMoney(fromAccount.balance())
            );
        }

        // Update customer account balances atomically
        jdbcTemplate.update(
                "UPDATE accounts SET balance = balance - ?, updated_at = ? WHERE id = ?",
                totalDebit, now, fromAccountId
        );
        jdbcTemplate.update(
                "UPDATE accounts SET balance = balance + ?, updated_at = ? WHERE id = ?",
                targetAmount, now, toAccountId
        );

        String transferStatus = (risk.decision() == RiskDecision.REVIEW) ? "FLAGGED_SETTLED" : "SETTLED";
        TransferResponse response = new TransferResponse(
                transferId.toString(),
                idempotencyKey,
                fromAccountId.toString(),
                toAccountId.toString(),
                sourceCurrency.name(),
                targetCurrency.name(),
                MoneyFormat.formatMoney(amount),
                MoneyFormat.formatMoney(fee),
                MoneyFormat.formatFxRate(fxRate),
                MoneyFormat.formatMoney(targetAmount),
                transferStatus,
                risk.riskScore(),
                risk.decision().name(),
                risk.reason(),
                AccountService.formatTimestamp(now)
        );
        String jsonBody = serializeJson(response);

        insertTransferRow(
                transferId, idempotencyKey, fromAccountId, toAccountId,
                sourceCurrency, targetCurrency, amount, fee, fxRate, targetAmount,
                transferStatus, risk.riskScore(), risk.decision().name(),
                counterpartyName, description, HttpStatus.CREATED.value(), jsonBody, now
        );

        // Insert balanced multi-leg double-entry ledger rows
        insertLedgerLegs(transferId, fromAccountId, toAccountId, sourceCurrency, targetCurrency, amount, fee, totalDebit, targetAmount, now);

        // Insert transactional outbox event(s)
        if (risk.decision() == RiskDecision.REVIEW) {
            jdbcTemplate.batchUpdate(
                    """
                    INSERT INTO outbox_events (aggregate_id, topic, event_type, payload, created_at)
                    VALUES (?, ?, ?, CAST(? AS jsonb), ?)
                    """,
                    List.of(
                            new Object[]{transferId, "payments.settled", "TransferSettled", jsonBody, now},
                            new Object[]{transferId, "payments.flagged", "TransferFlagged", jsonBody, now}
                    )
            );
        } else {
            insertOutboxEvent(transferId, "payments.settled", "TransferSettled", jsonBody, now);
        }

        return new TransferExecutionResult(HttpStatus.CREATED.value(), jsonBody, false);
    }

    private void insertTransferRow(
            UUID transferId,
            String idempotencyKey,
            UUID fromAccountId,
            UUID toAccountId,
            Currency sourceCurrency,
            Currency targetCurrency,
            BigDecimal amount,
            BigDecimal fee,
            BigDecimal fxRate,
            BigDecimal targetAmount,
            String status,
            int riskScore,
            String riskDecision,
            String counterpartyName,
            String description,
            int responseStatus,
            String responseBodyJson,
            OffsetDateTime createdAt
    ) {
        jdbcTemplate.update(
                """
                INSERT INTO transfers (
                    id, idempotency_key, from_account_id, to_account_id,
                    source_currency, target_currency, amount, fee, fx_rate, target_amount,
                    status, risk_score, risk_decision, counterparty_name, description,
                    response_status, response_body, created_at
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?)
                """,
                transferId,
                idempotencyKey,
                fromAccountId,
                toAccountId,
                sourceCurrency.name(),
                targetCurrency.name(),
                amount,
                fee,
                fxRate,
                targetAmount,
                status,
                riskScore,
                riskDecision,
                counterpartyName,
                description,
                responseStatus,
                responseBodyJson,
                createdAt
        );
    }

    private void insertLedgerLegs(
            UUID transferId,
            UUID fromAccountId,
            UUID toAccountId,
            Currency sourceCurrency,
            Currency targetCurrency,
            BigDecimal amount,
            BigDecimal fee,
            BigDecimal totalDebit,
            BigDecimal targetAmount,
            OffsetDateTime now
    ) {
        String sql = """
                INSERT INTO ledger_entries (transfer_id, account_id, entry_type, leg_type, currency, amount, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """;

        List<Object[]> legs;
        if (sourceCurrency == targetCurrency) {
            // Domestic: 3 legs (DEBIT sender, CREDIT receiver, CREDIT fee revenue)
            legs = List.of(
                    new Object[]{transferId, fromAccountId, "DEBIT", "PRINCIPAL", sourceCurrency.name(), totalDebit, now},
                    new Object[]{transferId, toAccountId, "CREDIT", "PRINCIPAL", sourceCurrency.name(), amount, now},
                    new Object[]{transferId, sourceCurrency.feeRevenueAccountId(), "CREDIT", "FEE", sourceCurrency.name(), fee, now}
            );
        } else {
            // Cross-currency FX: 5 legs (3 source-currency legs + 2 target-currency legs)
            legs = List.of(
                    new Object[]{transferId, fromAccountId, "DEBIT", "PRINCIPAL", sourceCurrency.name(), totalDebit, now},
                    new Object[]{transferId, sourceCurrency.fxLiquidityAccountId(), "CREDIT", "FX_BRIDGE", sourceCurrency.name(), amount, now},
                    new Object[]{transferId, sourceCurrency.feeRevenueAccountId(), "CREDIT", "FEE", sourceCurrency.name(), fee, now},
                    new Object[]{transferId, targetCurrency.fxLiquidityAccountId(), "DEBIT", "FX_BRIDGE", targetCurrency.name(), targetAmount, now},
                    new Object[]{transferId, toAccountId, "CREDIT", "PRINCIPAL", targetCurrency.name(), targetAmount, now}
            );
        }

        jdbcTemplate.batchUpdate(sql, legs);
    }

    private void insertOutboxEvent(UUID aggregateId, String topic, String eventType, String payloadJson, OffsetDateTime now) {
        jdbcTemplate.update(
                """
                INSERT INTO outbox_events (aggregate_id, topic, event_type, payload, created_at)
                VALUES (?, ?, ?, CAST(? AS jsonb), ?)
                """,
                aggregateId,
                topic,
                eventType,
                payloadJson,
                now
        );
    }

    private TransferExecutionResult recoverReplayedTransfer(String idempotencyKey) {
        StoredIdempotencyRow row = findExistingTransferByKey(idempotencyKey);
        if (row == null) {
            throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", "Concurrent duplicate transfer could not be loaded");
        }
        cacheIdempotency(idempotencyKey, row.responseStatus(), row.responseBody());
        return new TransferExecutionResult(row.responseStatus(), row.responseBody(), true);
    }

    private StoredIdempotencyRow findExistingTransferByKey(String idempotencyKey) {
        try {
            return jdbcTemplate.queryForObject(
                    """
                    SELECT response_status, response_body::text AS response_body
                    FROM transfers
                    WHERE idempotency_key = ?
                    """,
                    (rs, rowNum) -> new StoredIdempotencyRow(
                            rs.getInt("response_status"),
                            rs.getString("response_body")
                    ),
                    idempotencyKey
            );
        } catch (EmptyResultDataAccessException ex) {
            return null;
        }
    }

    private TransferExecutionResult getCachedIdempotency(String idempotencyKey) {
        String key = "idem:" + idempotencyKey;
        try {
            String raw = redisTemplate.opsForValue().get(key);
            if (raw == null || raw.isEmpty()) {
                return null;
            }
            int sep = raw.indexOf('|');
            if (sep <= 0) {
                return null;
            }
            int status = Integer.parseInt(raw.substring(0, sep));
            String body = raw.substring(sep + 1);
            return new TransferExecutionResult(status, body, true);
        } catch (Exception ex) {
            log.warn("Redis idempotency lookup failed for {}: {}", key, ex.getMessage());
            return null;
        }
    }

    private void cacheIdempotency(String idempotencyKey, int status, String jsonBody) {
        String key = "idem:" + idempotencyKey;
        try {
            redisTemplate.opsForValue().set(key, status + "|" + jsonBody, IDEMPOTENCY_TTL);
        } catch (Exception ex) {
            log.warn("Redis idempotency cache write failed for {}: {}", key, ex.getMessage());
        }
    }

    private String serializeJson(TransferResponse response) {
        try {
            return objectMapper.writeValueAsString(response);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize TransferResponse", ex);
        }
    }

    private static UUID parseUuid(String raw, String fieldName) {
        if (raw == null || raw.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_UUID", fieldName + " is required");
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_UUID", fieldName + " must be a valid UUID");
        }
    }

    private static boolean isUniqueViolation(DataIntegrityViolationException ex) {
        if (ex instanceof DuplicateKeyException) {
            return true;
        }
        Throwable cause = ex;
        while (cause != null) {
            if (cause instanceof SQLException sqlEx && PG_UNIQUE_VIOLATION.equals(sqlEx.getSQLState())) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }
}
