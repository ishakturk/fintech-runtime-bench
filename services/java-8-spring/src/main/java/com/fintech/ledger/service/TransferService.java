package com.fintech.ledger.service;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.ledger.dto.CachedIdempotencyResult;
import com.fintech.ledger.dto.CreateTransferRequest;
import com.fintech.ledger.dto.TransferResponse;
import com.fintech.ledger.exception.ApiException;
import com.fintech.ledger.model.Account;
import com.fintech.ledger.model.Currency;
import com.fintech.ledger.util.MoneyUtil;

@Service
public class TransferService {

    private static final Logger log = LoggerFactory.getLogger(TransferService.class);

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final IdempotencyService idempotencyService;
    private final FxRateService fxRateService;
    private final RiskScoringService riskScoringService;
    private final ObjectMapper objectMapper;

    public TransferService(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            IdempotencyService idempotencyService,
            FxRateService fxRateService,
            RiskScoringService riskScoringService,
            ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.idempotencyService = idempotencyService;
        this.fxRateService = fxRateService;
        this.riskScoringService = riskScoringService;
        this.objectMapper = objectMapper;
    }

    public TransferExecutionResult executeTransfer(String rawIdempotencyKey, CreateTransferRequest request) {
        if (rawIdempotencyKey == null || rawIdempotencyKey.trim().isEmpty()) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "MISSING_IDEMPOTENCY_KEY",
                    "Idempotency-Key header is required and must not be blank"
            );
        }
        final String idempotencyKey = rawIdempotencyKey.trim();
        if (idempotencyKey.length() > 128) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_IDEMPOTENCY_KEY",
                    "Idempotency-Key must be at most 128 characters"
            );
        }
        if (request == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Request body is required");
        }

        final UUID fromAccountId = parseUuid(request.getFromAccountId(), "from_account_id");
        final UUID toAccountId = parseUuid(request.getToAccountId(), "to_account_id");
        if (fromAccountId.equals(toAccountId)) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "SELF_TRANSFER_NOT_ALLOWED",
                    "from_account_id and to_account_id must be different"
            );
        }

        final BigDecimal amount = MoneyUtil.parseAmount(request.getAmount());
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_AMOUNT",
                    "amount must be a positive decimal string with up to 2 decimal places"
            );
        }

        final String counterpartyName = request.getCounterpartyName() != null
                ? request.getCounterpartyName().trim()
                : null;
        if (counterpartyName != null && counterpartyName.length() > 160) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_COUNTERPARTY_NAME",
                    "counterparty_name must be at most 160 characters"
            );
        }

        final String description = request.getDescription() != null
                ? request.getDescription().trim()
                : null;
        if (description != null && description.length() > 255) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_DESCRIPTION",
                    "description must be at most 255 characters"
            );
        }

        // Fast path: check Redis idempotency cache first
        CachedIdempotencyResult cached = idempotencyService.get(idempotencyKey);
        if (cached != null && cached.getBody() != null) {
            return new TransferExecutionResult(cached.getStatus(), cached.getBody(), true);
        }

        // Pass UUIDs in ascending string order matching PostgreSQL UUID ordering
        final UUID firstId;
        final UUID secondId;
        if (fromAccountId.toString().compareTo(toAccountId.toString()) <= 0) {
            firstId = fromAccountId;
            secondId = toAccountId;
        } else {
            firstId = toAccountId;
            secondId = fromAccountId;
        }

        TransferExecutionResult result;
        try {
            result = transactionTemplate.execute(txStatus -> executeInTransaction(
                    idempotencyKey,
                    fromAccountId,
                    toAccountId,
                    firstId,
                    secondId,
                    amount,
                    counterpartyName,
                    description
            ));
        } catch (DataIntegrityViolationException ex) {
            if (isUniqueViolation(ex)) {
                CachedIdempotencyResult existing = findExistingTransferByKey(idempotencyKey);
                if (existing != null) {
                    idempotencyService.put(idempotencyKey, existing.getStatus(), existing.getBody());
                    return new TransferExecutionResult(existing.getStatus(), existing.getBody(), true);
                }
            }
            throw ex;
        }

        if (result == null) {
            throw new IllegalStateException("Transfer transaction returned null result");
        }

        // Cache completed (201 settled / 422 blocked) or DB-replayed transfer in Redis
        idempotencyService.put(idempotencyKey, result.getStatus(), result.getBody());
        return result;
    }

    private TransferExecutionResult executeInTransaction(
            String idempotencyKey,
            UUID fromAccountId,
            UUID toAccountId,
            UUID firstId,
            UUID secondId,
            BigDecimal amount,
            String counterpartyName,
            String description) {
        // 1. Deadlock-free lock on the two customer accounts in sorted UUID order
        List<Account> lockedAccounts = jdbcTemplate.query(
                "SELECT id, owner_name, iban, currency, account_type, balance, risk_tier, created_at "
                        + "FROM accounts WHERE id IN (?, ?) AND account_type = 'CUSTOMER' ORDER BY id ASC FOR UPDATE",
                AccountService.ACCOUNT_ROW_MAPPER,
                firstId,
                secondId
        );
        if (lockedAccounts.size() < 2) {
            throw new ApiException(
                    HttpStatus.NOT_FOUND,
                    "ACCOUNT_NOT_FOUND",
                    "Source or destination customer account not found"
            );
        }

        // 2. Re-check DB idempotency under account lock so concurrent storms replay cleanly
        CachedIdempotencyResult existing = findExistingTransferByKey(idempotencyKey);
        if (existing != null) {
            return new TransferExecutionResult(existing.getStatus(), existing.getBody(), true);
        }

        Account fromAccount = null;
        Account toAccount = null;
        for (Account acc : lockedAccounts) {
            if (acc.getId().equals(fromAccountId)) {
                fromAccount = acc;
            } else if (acc.getId().equals(toAccountId)) {
                toAccount = acc;
            }
        }
        if (fromAccount == null || toAccount == null) {
            throw new ApiException(
                    HttpStatus.NOT_FOUND,
                    "ACCOUNT_NOT_FOUND",
                    "Source or destination customer account not found"
            );
        }

        Currency sourceCurrency = fromAccount.getCurrency();
        Currency targetCurrency = toAccount.getCurrency();

        // 3. Calculate exact tiered fee & FX conversion
        BigDecimal fee = MoneyUtil.calculateFee(amount, sourceCurrency, targetCurrency);
        BigDecimal fxRate = fxRateService.getRate(sourceCurrency, targetCurrency);
        BigDecimal targetAmount = sourceCurrency == targetCurrency
                ? amount
                : MoneyUtil.convertFx(amount, fxRate);
        if (targetAmount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_AMOUNT",
                    "Converted target_amount must be greater than 0.00"
            );
        }

        // 4. Inline sanctions screening & real-time risk scoring
        RiskScoringService.RiskResult risk = riskScoringService.evaluate(
                fromAccount,
                toAccount,
                amount,
                counterpartyName
        );

        UUID transferId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);

        // 5. Handle BLOCK decision (risk_score >= 80)
        if ("BLOCK".equals(risk.getDecision())) {
            TransferResponse blockedResponse = new TransferResponse(
                    transferId.toString(),
                    idempotencyKey,
                    fromAccountId.toString(),
                    toAccountId.toString(),
                    sourceCurrency.name(),
                    targetCurrency.name(),
                    MoneyUtil.formatAmount(amount),
                    MoneyUtil.formatAmount(fee),
                    MoneyUtil.formatRate(fxRate),
                    MoneyUtil.formatAmount(targetAmount),
                    "BLOCKED",
                    risk.getScore(),
                    "BLOCK",
                    "Transfer blocked by sanctions/risk engine",
                    MoneyUtil.formatTimestamp(now)
            );
            String responseJson = serializeJson(blockedResponse);

            insertTransferRow(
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
                    risk.getScore(),
                    "BLOCK",
                    counterpartyName,
                    description,
                    HttpStatus.UNPROCESSABLE_ENTITY.value(),
                    responseJson,
                    now
            );

            insertOutboxEvent(transferId, "payments.flagged", "TRANSFER_BLOCKED", responseJson, now);
            return new TransferExecutionResult(HttpStatus.UNPROCESSABLE_ENTITY.value(), responseJson, false);
        }

        // 6. Check sufficient funds for APPROVE or REVIEW
        BigDecimal totalDebit = MoneyUtil.scaleAmount(amount.add(fee));
        if (fromAccount.getBalance().compareTo(totalDebit) < 0) {
            throw new ApiException(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "INSUFFICIENT_FUNDS",
                    "Insufficient funds: required " + MoneyUtil.formatAmount(totalDebit)
                            + " " + sourceCurrency.name()
                            + ", available " + MoneyUtil.formatAmount(fromAccount.getBalance())
            );
        }

        // 7. Update locked customer account balances
        jdbcTemplate.update(
                "UPDATE accounts SET balance = balance - ?, updated_at = ? WHERE id = ?",
                totalDebit,
                now,
                fromAccountId
        );
        jdbcTemplate.update(
                "UPDATE accounts SET balance = balance + ?, updated_at = ? WHERE id = ?",
                targetAmount,
                now,
                toAccountId
        );

        String transferStatus = "REVIEW".equals(risk.getDecision()) ? "FLAGGED_SETTLED" : "SETTLED";
        String reason = "REVIEW".equals(risk.getDecision()) ? "Flagged for compliance review" : null;

        TransferResponse settledResponse = new TransferResponse(
                transferId.toString(),
                idempotencyKey,
                fromAccountId.toString(),
                toAccountId.toString(),
                sourceCurrency.name(),
                targetCurrency.name(),
                MoneyUtil.formatAmount(amount),
                MoneyUtil.formatAmount(fee),
                MoneyUtil.formatRate(fxRate),
                MoneyUtil.formatAmount(targetAmount),
                transferStatus,
                risk.getScore(),
                risk.getDecision(),
                reason,
                MoneyUtil.formatTimestamp(now)
        );
        String responseJson = serializeJson(settledResponse);

        // 8. Persist transfer record
        insertTransferRow(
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
                transferStatus,
                risk.getScore(),
                risk.getDecision(),
                counterpartyName,
                description,
                HttpStatus.CREATED.value(),
                responseJson,
                now
        );

        // 9. Insert balanced multi-leg double-entry ledger entries (system accounts are never row-locked)
        if (sourceCurrency == targetCurrency) {
            insertLedgerEntry(transferId, fromAccountId, "DEBIT", "PRINCIPAL", sourceCurrency, totalDebit, now);
            insertLedgerEntry(transferId, toAccountId, "CREDIT", "PRINCIPAL", sourceCurrency, amount, now);
            insertLedgerEntry(
                    transferId,
                    sourceCurrency.getFeeRevenueAccountId(),
                    "CREDIT",
                    "FEE",
                    sourceCurrency,
                    fee,
                    now
            );
        } else {
            // Source currency leg
            insertLedgerEntry(transferId, fromAccountId, "DEBIT", "PRINCIPAL", sourceCurrency, totalDebit, now);
            insertLedgerEntry(
                    transferId,
                    sourceCurrency.getFxLiquidityAccountId(),
                    "CREDIT",
                    "FX_BRIDGE",
                    sourceCurrency,
                    amount,
                    now
            );
            insertLedgerEntry(
                    transferId,
                    sourceCurrency.getFeeRevenueAccountId(),
                    "CREDIT",
                    "FEE",
                    sourceCurrency,
                    fee,
                    now
            );
            // Target currency leg
            insertLedgerEntry(
                    transferId,
                    targetCurrency.getFxLiquidityAccountId(),
                    "DEBIT",
                    "FX_BRIDGE",
                    targetCurrency,
                    targetAmount,
                    now
            );
            insertLedgerEntry(transferId, toAccountId, "CREDIT", "PRINCIPAL", targetCurrency, targetAmount, now);
        }

        // 10. Insert transactional outbox event(s)
        insertOutboxEvent(transferId, "payments.settled", "TRANSFER_SETTLED", responseJson, now);
        if ("REVIEW".equals(risk.getDecision())) {
            insertOutboxEvent(transferId, "payments.flagged", "TRANSFER_FLAGGED", responseJson, now);
        }

        return new TransferExecutionResult(HttpStatus.CREATED.value(), responseJson, false);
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
            OffsetDateTime createdAt) {
        jdbcTemplate.update(
                "INSERT INTO transfers ("
                        + "id, idempotency_key, from_account_id, to_account_id, "
                        + "source_currency, target_currency, amount, fee, fx_rate, target_amount, "
                        + "status, risk_score, risk_decision, counterparty_name, description, "
                        + "response_status, response_body, created_at"
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?)",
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
                Integer.valueOf(riskScore),
                riskDecision,
                counterpartyName,
                description,
                Integer.valueOf(responseStatus),
                responseBodyJson,
                createdAt
        );
    }

    private void insertLedgerEntry(
            UUID transferId,
            UUID accountId,
            String entryType,
            String legType,
            Currency currency,
            BigDecimal amount,
            OffsetDateTime createdAt) {
        jdbcTemplate.update(
                "INSERT INTO ledger_entries (transfer_id, account_id, entry_type, leg_type, currency, amount, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?)",
                transferId,
                accountId,
                entryType,
                legType,
                currency.name(),
                amount,
                createdAt
        );
    }

    private void insertOutboxEvent(
            UUID aggregateId,
            String topic,
            String eventType,
            String payloadJson,
            OffsetDateTime createdAt) {
        jdbcTemplate.update(
                "INSERT INTO outbox_events (aggregate_id, topic, event_type, payload, created_at) "
                        + "VALUES (?, ?, ?, ?::jsonb, ?)",
                aggregateId,
                topic,
                eventType,
                payloadJson,
                createdAt
        );
    }

    private CachedIdempotencyResult findExistingTransferByKey(String idempotencyKey) {
        List<CachedIdempotencyResult> rows = jdbcTemplate.query(
                "SELECT response_status, response_body::text AS response_body FROM transfers WHERE idempotency_key = ?",
                (rs, rowNum) -> new CachedIdempotencyResult(
                        rs.getInt("response_status"),
                        rs.getString("response_body")
                ),
                idempotencyKey
        );
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static boolean isUniqueViolation(DataIntegrityViolationException ex) {
        if (ex instanceof DuplicateKeyException) {
            return true;
        }
        Throwable cause = ex;
        while (cause != null) {
            if (cause instanceof SQLException) {
                if ("23505".equals(((SQLException) cause).getSQLState())) {
                    return true;
                }
            }
            cause = cause.getCause();
        }
        return false;
    }

    private static UUID parseUuid(String raw, String fieldName) {
        if (raw == null || raw.trim().isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_" + fieldName.toUpperCase(), fieldName + " is required");
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException ex) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_" + fieldName.toUpperCase(),
                    fieldName + " must be a valid UUID"
            );
        }
    }

    private String serializeJson(TransferResponse response) {
        try {
            return objectMapper.writeValueAsString(response);
        } catch (JsonProcessingException ex) {
            log.error("Failed to serialize TransferResponse", ex);
            throw new IllegalStateException("Failed to serialize TransferResponse", ex);
        }
    }

    public static final class TransferExecutionResult {
        private final int status;
        private final String body;
        private final boolean replayed;

        public TransferExecutionResult(int status, String body, boolean replayed) {
            this.status = status;
            this.body = body;
            this.replayed = replayed;
        }

        public int getStatus() {
            return status;
        }

        public String getBody() {
            return body;
        }

        public boolean isReplayed() {
            return replayed;
        }
    }
}
