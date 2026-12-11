package com.fintech.ledger.service;

import com.fintech.ledger.dto.AccountResponse;
import com.fintech.ledger.dto.CreateAccountRequest;
import com.fintech.ledger.dto.LedgerEntryItem;
import com.fintech.ledger.dto.StatementResponse;
import com.fintech.ledger.exception.ApiException;
import com.fintech.ledger.model.AccountRow;
import com.fintech.ledger.model.Currency;
import com.fintech.ledger.model.LedgerEntryRow;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

@Service
public class AccountService {

    static final RowMapper<AccountRow> ACCOUNT_ROW_MAPPER = (rs, rowNum) -> new AccountRow(
            rs.getObject("id", UUID.class),
            rs.getString("owner_name"),
            rs.getString("iban"),
            Currency.parse(rs.getString("currency").trim()),
            rs.getString("account_type"),
            MoneyFormat.scaleMoney(rs.getBigDecimal("balance")),
            rs.getString("risk_tier"),
            rs.getObject("created_at", OffsetDateTime.class)
    );

    static final RowMapper<LedgerEntryRow> LEDGER_ROW_MAPPER = (rs, rowNum) -> new LedgerEntryRow(
            rs.getLong("id"),
            rs.getObject("transfer_id", UUID.class),
            rs.getObject("account_id", UUID.class),
            rs.getString("entry_type"),
            rs.getString("leg_type"),
            Currency.parse(rs.getString("currency").trim()),
            MoneyFormat.scaleMoney(rs.getBigDecimal("amount")),
            rs.getObject("created_at", OffsetDateTime.class)
    );

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;

    public AccountService(JdbcTemplate jdbcTemplate, TransactionTemplate transactionTemplate) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
    }

    public AccountResponse createAccount(CreateAccountRequest request) {
        if (request == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Request body is required");
        }
        if (request.ownerName() == null || request.ownerName().isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_OWNER_NAME", "owner_name is required");
        }
        String ownerName = request.ownerName().trim();
        if (ownerName.length() > 160) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_OWNER_NAME", "owner_name must be <= 160 characters");
        }

        Currency currency = Currency.parse(request.currency());
        BigDecimal initialBalance = MoneyFormat.parseNonNegativeMoney(request.initialBalance(), "initial_balance");
        String riskTier = parseRiskTier(request.riskTier());

        String iban;
        if (request.iban() == null || request.iban().isBlank()) {
            iban = generateIban(currency);
        } else {
            iban = request.iban().trim().toUpperCase(Locale.ROOT);
            if (iban.length() > 34) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_IBAN", "iban must be <= 34 characters");
            }
        }

        UUID accountId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);

        try {
            transactionTemplate.executeWithoutResult(status -> {
                jdbcTemplate.update(
                        """
                        INSERT INTO accounts (id, owner_name, iban, currency, account_type, balance, risk_tier, created_at, updated_at)
                        VALUES (?, ?, ?, ?, 'CUSTOMER', ?, ?, ?, ?)
                        """,
                        accountId,
                        ownerName,
                        iban,
                        currency.name(),
                        initialBalance,
                        riskTier,
                        now,
                        now
                );

                if (initialBalance.compareTo(BigDecimal.ZERO) > 0) {
                    jdbcTemplate.batchUpdate(
                            """
                            INSERT INTO ledger_entries (transfer_id, account_id, entry_type, leg_type, currency, amount, created_at)
                            VALUES (NULL, ?, ?, 'OPENING', ?, ?, ?)
                            """,
                            List.of(
                                    new Object[]{currency.equityFundingAccountId(), "DEBIT", currency.name(), initialBalance, now},
                                    new Object[]{accountId, "CREDIT", currency.name(), initialBalance, now}
                            )
                    );
                }
            });
        } catch (DuplicateKeyException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "DUPLICATE_IBAN", "An account with this IBAN already exists");
        }

        return new AccountResponse(
                accountId.toString(),
                ownerName,
                iban,
                currency.name(),
                MoneyFormat.formatMoney(initialBalance),
                riskTier,
                formatTimestamp(now)
        );
    }

    public StatementResponse getStatement(UUID accountId, int limit, int offset) {
        if (limit < 1 || limit > 200) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_LIMIT", "limit must be between 1 and 200");
        }
        if (offset < 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_OFFSET", "offset must be >= 0");
        }

        AccountRow account;
        try {
            account = jdbcTemplate.queryForObject(
                    """
                    SELECT id, owner_name, iban, currency, account_type, balance, risk_tier, created_at
                    FROM accounts
                    WHERE id = ?
                    """,
                    ACCOUNT_ROW_MAPPER,
                    accountId
            );
        } catch (EmptyResultDataAccessException ex) {
            throw new ApiException(HttpStatus.NOT_FOUND, "ACCOUNT_NOT_FOUND", "Account not found: " + accountId);
        }

        if (account == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "ACCOUNT_NOT_FOUND", "Account not found: " + accountId);
        }

        Long totalEntries = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ledger_entries WHERE account_id = ?",
                Long.class,
                accountId
        );

        List<LedgerEntryRow> rows = jdbcTemplate.query(
                """
                SELECT id, transfer_id, account_id, entry_type, leg_type, currency, amount, created_at
                FROM ledger_entries
                WHERE account_id = ?
                ORDER BY id DESC
                LIMIT ? OFFSET ?
                """,
                LEDGER_ROW_MAPPER,
                accountId,
                limit,
                offset
        );

        List<LedgerEntryItem> items = rows.stream()
                .map(row -> new LedgerEntryItem(
                        row.id(),
                        row.transferId() != null ? row.transferId().toString() : null,
                        row.accountId().toString(),
                        row.entryType(),
                        row.legType(),
                        row.currency().name(),
                        MoneyFormat.formatMoney(row.amount()),
                        formatTimestamp(row.createdAt())
                ))
                .toList();

        return new StatementResponse(
                toAccountResponse(account),
                items,
                totalEntries != null ? totalEntries : 0L,
                limit,
                offset
        );
    }

    static AccountResponse toAccountResponse(AccountRow row) {
        return new AccountResponse(
                row.id().toString(),
                row.ownerName(),
                row.iban(),
                row.currency().name(),
                MoneyFormat.formatMoney(row.balance()),
                row.riskTier(),
                formatTimestamp(row.createdAt())
        );
    }

    static String formatTimestamp(OffsetDateTime ts) {
        return ts.withOffsetSameInstant(ZoneOffset.UTC).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }

    private static String parseRiskTier(String raw) {
        if (raw == null || raw.isBlank()) {
            return "STANDARD";
        }
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "STANDARD" -> "STANDARD";
            case "HIGH" -> "HIGH";
            case "VIP" -> "VIP";
            default -> throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_RISK_TIER",
                    "risk_tier must be one of STANDARD, HIGH, VIP"
            );
        };
    }

    private static String generateIban(Currency currency) {
        String hex = UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT);
        return currency.ibanPrefix() + hex.substring(0, 22);
    }
}
