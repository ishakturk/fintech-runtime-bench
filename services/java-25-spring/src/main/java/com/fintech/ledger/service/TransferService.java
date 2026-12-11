package com.fintech.ledger.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.ledger.domain.AccountRecord;
import com.fintech.ledger.domain.Currency;
import com.fintech.ledger.domain.MoneyUtil;
import com.fintech.ledger.domain.RiskDecision;
import com.fintech.ledger.domain.SystemAccounts;
import com.fintech.ledger.dto.CreateTransferRequest;
import com.fintech.ledger.dto.TransferResponse;
import com.fintech.ledger.exception.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
public class TransferService {

    private static final Logger log = LoggerFactory.getLogger(TransferService.class);
    private static final Duration IDEMPOTENCY_TTL = Duration.ofSeconds(3600);
    private static final String TOPIC_SETTLED = "payments.settled";
    private static final String TOPIC_FLAGGED = "payments.flagged";

    private static final RowMapper<AccountRecord> ACCOUNT_ROW_MAPPER = (rs, rowNum) -> new AccountRecord(
            rs.getObject("id", UUID.class),
            rs.getString("owner_name"),
            rs.getString("iban"),
            Currency.fromString(rs.getString("currency")),
            MoneyUtil.scaleMoney(rs.getBigDecimal("balance")),
            rs.getString("risk_tier"),
            rs.getObject("created_at", OffsetDateTime.class)
    );

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final StringRedisTemplate redisTemplate;
    private final FeeCalculator feeCalculator;
    private final FxRateService fxRateService;
    private final RiskScoringService riskScoringService;
    private final ObjectMapper objectMapper;

    public TransferService(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            StringRedisTemplate redisTemplate,
            FeeCalculator feeCalculator,
            FxRateService fxRateService,
            RiskScoringService riskScoringService,
            ObjectMapper objectMapper
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.redisTemplate = redisTemplate;
        this.feeCalculator = feeCalculator;
        this.fxRateService = fxRateService;
        this.riskScoringService = riskScoringService;
        this.objectMapper = objectMapper;
    }

    public TransferResult executeTransfer(String rawIdempotencyKey, CreateTransferRequest request) {
        if (rawIdempotencyKey == null || rawIdempotencyKey.isBlank()) {
            throw ApiException.badRequest("MISSING_IDEMPOTENCY_KEY", "Idempotency-Key header is required");
        }
        String idempotencyKey = rawIdempotencyKey.trim();
        if (idempotencyKey.length() > 128) {
            throw ApiException.badRequest("INVALID_IDEMPOTENCY_KEY", "Idempotency-Key must be at most 128 characters");
        }
        if (request == null) {
            throw ApiException.badRequest("INVALID_REQUEST", "Request body is required");
        }

        UUID fromAccountId = parseUuid(request.fromAccountId(), "from_account_id");
        UUID toAccountId = parseUuid(request.toAccountId(), "to_account_id");
        if (fromAccountId.equals(toAccountId)) {
            throw ApiException.badRequest("SELF_TRANSFER_NOT_ALLOWED",
                    "from_account_id and to_account_id must be different");
        }

        BigDecimal amount;
        try {
            amount = MoneyUtil.parsePositiveMoney(request.amount(), "amount");
        } catch (IllegalArgumentException ex) {
            throw ApiException.badRequest("INVALID_AMOUNT", ex.getMessage());
        }

        String counterpartyName = request.counterpartyName() != null ? request.counterpartyName().trim() : null;
        if (counterpartyName != null && counterpartyName.length() > 160) {
            throw ApiException.badRequest("INVALID_COUNTERPARTY_NAME",
                    "counterparty_name must be at most 160 characters");
        }
        String description = request.description() != null ? request.description().trim() : null;
        if (description != null && description.length() > 255) {
            throw ApiException.badRequest("INVALID_DESCRIPTION", "description must be at most 255 characters");
        }

        // Fast path: check Redis idempotency cache before opening a DB transaction
        TransferResult cached = getCachedIdempotency(idempotencyKey);
        if (cached != null) {
            return cached;
        }

        TransferResult result;
        try {
            result = transactionTemplate.execute(txStatus -> executeInTransaction(
                    idempotencyKey,
                    fromAccountId,
                    toAccountId,
                    amount,
                    counterpartyName,
                    description
            ));
        } catch (DuplicateKeyException ex) {
            // Concurrency safety net: another transaction committed this idempotency_key simultaneously
            result = loadExistingTransfer(idempotencyKey);
            if (result == null) {
                throw ex;
            }
        }

        if (result == null) {
            throw new IllegalStateException("Transfer transaction returned null");
        }

        cacheIdempotency(idempotencyKey, result.statusCode(), result.responseBodyJson());
        return result;
    }

    private TransferResult executeInTransaction(
            String idempotencyKey,
            UUID fromAccountId,
            UUID toAccountId,
            BigDecimal amount,
            String counterpartyName,
            String description
    ) {
        // Deadlock-free lock acquisition: lock only the two customer accounts in sorted UUID order
        List<AccountRecord> locked = jdbcTemplate.query(
                """
                SELECT id, owner_name, iban, currency, balance, risk_tier, created_at
                FROM accounts
                WHERE id IN (?, ?) AND account_type = 'CUSTOMER'
                ORDER BY id ASC
                FOR UPDATE
                """,
                ACCOUNT_ROW_MAPPER,
                fromAccountId,
                toAccountId
        );

        if (locked.size() < 2) {
            throw ApiException.notFound("ACCOUNT_NOT_FOUND", "One or both customer accounts were not found");
        }

        // Under concurrent idempotency storms, once row locks are acquired, check whether the
        // winning request already committed this idempotency_key before touching balances or velocity.
        TransferResult existing = loadExistingTransfer(idempotencyKey);
        if (existing != null) {
            return existing;
        }

        AccountRecord fromAccount;
        AccountRecord toAccount;
        if (locked.get(0).id().equals(fromAccountId)) {
            fromAccount = locked.get(0);
            toAccount = locked.get(1);
        } else {
            fromAccount = locked.get(1);
            toAccount = locked.get(0);
        }

        Currency sourceCurrency = fromAccount.currency();
        Currency targetCurrency = toAccount.currency();
        BigDecimal fxRate = fxRateService.getRate(sourceCurrency, targetCurrency);
        BigDecimal fee = feeCalculator.calculateFee(amount, sourceCurrency, targetCurrency);
        BigDecimal targetAmount = (sourceCurrency == targetCurrency)
                ? amount
                : MoneyUtil.scaleMoney(amount.multiply(fxRate));

        if (targetAmount.compareTo(BigDecimal.ZERO) <= 0) {
            throw ApiException.badRequest("INVALID_TARGET_AMOUNT",
                    "Converted target_amount must be greater than 0.00");
        }

        RiskScoringService.RiskAssessment risk = riskScoringService.evaluate(
                fromAccount,
                toAccount,
                counterpartyName,
                amount
        );

        UUID transferId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);

        if (risk.decision() == RiskDecision.BLOCK) {
            TransferResponse response = buildTransferResponse(
                    transferId,
                    idempotencyKey,
                    fromAccountId,
                    toAccountId,
                    sourceCurrency,
                    targetCurrency,
                    amount,
                    fee,
                    fxRate,
                    targetAmount,
                    "BLOCKED",
                    risk.score(),
                    RiskDecision.BLOCK,
                    "Blocked by inline sanctions/risk screening",
                    now
            );
            String json = serializeResponse(response);

            insertTransferRow(
                    transferId, idempotencyKey, fromAccountId, toAccountId,
                    sourceCurrency, targetCurrency, amount, fee, fxRate, targetAmount,
                    "BLOCKED", risk.score(), RiskDecision.BLOCK, counterpartyName, description,
                    422, json, now
            );
            insertOutboxEvent(transferId, TOPIC_FLAGGED, "TRANSFER_BLOCKED", json);

            return new TransferResult(422, json, false);
        }

        BigDecimal totalDebit = amount.add(fee);
        if (fromAccount.balance().compareTo(totalDebit) < 0) {
            throw ApiException.unprocessable("INSUFFICIENT_FUNDS",
                    "Insufficient funds for transfer amount plus fee");
        }

        String status = (risk.decision() == RiskDecision.REVIEW) ? "FLAGGED_SETTLED" : "SETTLED";
        String reason = (risk.decision() == RiskDecision.REVIEW) ? "Flagged for compliance review" : null;

        TransferResponse response = buildTransferResponse(
                transferId,
                idempotencyKey,
                fromAccountId,
                toAccountId,
                sourceCurrency,
                targetCurrency,
                amount,
                fee,
                fxRate,
                targetAmount,
                status,
                risk.score(),
                risk.decision(),
                reason,
                now
        );
        String json = serializeResponse(response);

        // Update locked customer balances atomically
        jdbcTemplate.update(
                "UPDATE accounts SET balance = balance - ?, updated_at = NOW() WHERE id = ?",
                totalDebit,
                fromAccountId
        );
        jdbcTemplate.update(
                "UPDATE accounts SET balance = balance + ?, updated_at = NOW() WHERE id = ?",
                targetAmount,
                toAccountId
        );

        insertTransferRow(
                transferId, idempotencyKey, fromAccountId, toAccountId,
                sourceCurrency, targetCurrency, amount, fee, fxRate, targetAmount,
                status, risk.score(), risk.decision(), counterpartyName, description,
                201, json, now
        );

        insertLedgerLegs(
                transferId,
                fromAccountId,
                toAccountId,
                sourceCurrency,
                targetCurrency,
                amount,
                fee,
                totalDebit,
                targetAmount
        );

        insertOutboxEvent(transferId, TOPIC_SETTLED, "TRANSFER_SETTLED", json);
        if (risk.decision() == RiskDecision.REVIEW) {
            insertOutboxEvent(transferId, TOPIC_FLAGGED, "TRANSFER_FLAGGED", json);
        }

        return new TransferResult(201, json, false);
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
            RiskDecision riskDecision,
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
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?)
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
                riskDecision.name(),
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
            BigDecimal targetAmount
    ) {
        String sql = """
                INSERT INTO ledger_entries (transfer_id, account_id, entry_type, leg_type, currency, amount)
                VALUES (?, ?, ?, ?, ?, ?)
                """;

        List<Object[]> batch = new ArrayList<>(5);
        if (sourceCurrency == targetCurrency) {
            batch.add(new Object[]{transferId, fromAccountId, "DEBIT", "PRINCIPAL", sourceCurrency.name(), totalDebit});
            batch.add(new Object[]{transferId, toAccountId, "CREDIT", "PRINCIPAL", sourceCurrency.name(), amount});
            batch.add(new Object[]{transferId, SystemAccounts.feeRevenue(sourceCurrency), "CREDIT", "FEE", sourceCurrency.name(), fee});
        } else {
            batch.add(new Object[]{transferId, fromAccountId, "DEBIT", "PRINCIPAL", sourceCurrency.name(), totalDebit});
            batch.add(new Object[]{transferId, SystemAccounts.fxLiquidity(sourceCurrency), "CREDIT", "FX_BRIDGE", sourceCurrency.name(), amount});
            batch.add(new Object[]{transferId, SystemAccounts.feeRevenue(sourceCurrency), "CREDIT", "FEE", sourceCurrency.name(), fee});
            batch.add(new Object[]{transferId, SystemAccounts.fxLiquidity(targetCurrency), "DEBIT", "FX_BRIDGE", targetCurrency.name(), targetAmount});
            batch.add(new Object[]{transferId, toAccountId, "CREDIT", "PRINCIPAL", targetCurrency.name(), targetAmount});
        }

        jdbcTemplate.batchUpdate(sql, batch);
    }

    private void insertOutboxEvent(UUID aggregateId, String topic, String eventType, String payloadJson) {
        jdbcTemplate.update(
                """
                INSERT INTO outbox_events (aggregate_id, topic, event_type, payload)
                VALUES (?, ?, ?, CAST(? AS jsonb))
                """,
                aggregateId,
                topic,
                eventType,
                payloadJson
        );
    }

    private TransferResult loadExistingTransfer(String idempotencyKey) {
        List<TransferResult> rows = jdbcTemplate.query(
                """
                SELECT response_status, response_body::text AS body
                FROM transfers
                WHERE idempotency_key = ?
                """,
                (rs, rowNum) -> new TransferResult(
                        rs.getInt("response_status"),
                        rs.getString("body"),
                        true
                ),
                idempotencyKey
        );
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private TransferResult getCachedIdempotency(String idempotencyKey) {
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
            return new TransferResult(status, body, true);
        } catch (Exception ex) {
            log.warn("Redis idempotency lookup failed for {}: {}", key, ex.getMessage());
            return null;
        }
    }

    private void cacheIdempotency(String idempotencyKey, int statusCode, String bodyJson) {
        String key = "idem:" + idempotencyKey;
        try {
            redisTemplate.opsForValue().set(key, statusCode + "|" + bodyJson, IDEMPOTENCY_TTL);
        } catch (Exception ex) {
            log.warn("Failed to cache idempotency result for {}: {}", key, ex.getMessage());
        }
    }

    private TransferResponse buildTransferResponse(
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
            RiskDecision riskDecision,
            String reason,
            OffsetDateTime createdAt
    ) {
        return new TransferResponse(
                transferId.toString(),
                idempotencyKey,
                fromAccountId.toString(),
                toAccountId.toString(),
                sourceCurrency.name(),
                targetCurrency.name(),
                MoneyUtil.formatMoney(amount),
                MoneyUtil.formatMoney(fee),
                MoneyUtil.formatFx(fxRate),
                MoneyUtil.formatMoney(targetAmount),
                status,
                riskScore,
                riskDecision.name(),
                reason,
                AccountService.formatUtc(createdAt)
        );
    }

    private String serializeResponse(TransferResponse response) {
        try {
            return objectMapper.writeValueAsString(response);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize TransferResponse", ex);
        }
    }

    private static UUID parseUuid(String raw, String fieldName) {
        if (raw == null || raw.isBlank()) {
            throw ApiException.badRequest("INVALID_UUID", fieldName + " is required");
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException ex) {
            throw ApiException.badRequest("INVALID_UUID", "Invalid UUID for " + fieldName + ": " + raw);
        }
    }

    public record TransferResult(int statusCode, String responseBodyJson, boolean replayed) {
    }
}
