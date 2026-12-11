package com.fintech.ledger.service;

import com.fintech.ledger.domain.AccountRecord;
import com.fintech.ledger.domain.Currency;
import com.fintech.ledger.domain.MoneyUtil;
import com.fintech.ledger.domain.RiskTier;
import com.fintech.ledger.domain.SystemAccounts;
import com.fintech.ledger.dto.AccountResponse;
import com.fintech.ledger.dto.CreateAccountRequest;
import com.fintech.ledger.dto.LedgerEntryItem;
import com.fintech.ledger.dto.StatementResponse;
import com.fintech.ledger.exception.ApiException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

@Service
public class AccountService {

    private static final DateTimeFormatter ISO_UTC = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

    private static final RowMapper<AccountRecord> ACCOUNT_ROW_MAPPER = (rs, rowNum) -> new AccountRecord(
            rs.getObject("id", UUID.class),
            rs.getString("owner_name"),
            rs.getString("iban"),
            Currency.fromString(rs.getString("currency")),
            MoneyUtil.scaleMoney(rs.getBigDecimal("balance")),
            rs.getString("risk_tier"),
            rs.getObject("created_at", OffsetDateTime.class)
    );

    private static final RowMapper<LedgerEntryItem> LEDGER_ITEM_MAPPER = (rs, rowNum) -> {
        UUID transferId = rs.getObject("transfer_id", UUID.class);
        OffsetDateTime createdAt = rs.getObject("created_at", OffsetDateTime.class);
        return new LedgerEntryItem(
                rs.getLong("id"),
                transferId != null ? transferId.toString() : null,
                rs.getObject("account_id", UUID.class).toString(),
                rs.getString("entry_type"),
                rs.getString("leg_type"),
                rs.getString("currency").trim(),
                MoneyUtil.formatMoney(rs.getBigDecimal("amount")),
                formatUtc(createdAt)
        );
    };

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;

    public AccountService(JdbcTemplate jdbcTemplate, TransactionTemplate transactionTemplate) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
    }

    public AccountResponse createAccount(CreateAccountRequest request) {
        if (request == null) {
            throw ApiException.badRequest("INVALID_REQUEST", "Request body is required");
        }
        String ownerName = request.ownerName() == null ? "" : request.ownerName().trim();
        if (ownerName.isEmpty() || ownerName.length() > 160) {
            throw ApiException.badRequest("INVALID_OWNER_NAME", "owner_name must be between 1 and 160 characters");
        }

        Currency currency;
        try {
            currency = Currency.fromString(request.currency());
        } catch (IllegalArgumentException ex) {
            throw ApiException.badRequest("INVALID_CURRENCY", ex.getMessage());
        }

        BigDecimal initialBalance;
        try {
            initialBalance = MoneyUtil.parseMoney(request.initialBalance(), "initial_balance");
        } catch (IllegalArgumentException ex) {
            throw ApiException.badRequest("INVALID_INITIAL_BALANCE", ex.getMessage());
        }

        RiskTier riskTier;
        try {
            riskTier = RiskTier.fromStringOrDefault(request.riskTier());
        } catch (IllegalArgumentException ex) {
            throw ApiException.badRequest("INVALID_RISK_TIER", ex.getMessage());
        }

        UUID accountId = UUID.randomUUID();
        String iban;
        if (request.iban() == null || request.iban().isBlank()) {
            iban = generateIban(currency, accountId);
        } else {
            iban = request.iban().trim().toUpperCase(Locale.ROOT);
            if (iban.length() > 34) {
                throw ApiException.badRequest("INVALID_IBAN", "iban must be at most 34 characters");
            }
        }

        try {
            AccountRecord created = transactionTemplate.execute(status -> {
                OffsetDateTime createdAt = jdbcTemplate.queryForObject(
                        """
                        INSERT INTO accounts (id, owner_name, iban, currency, account_type, balance, risk_tier)
                        VALUES (?, ?, ?, ?, 'CUSTOMER', ?, ?)
                        RETURNING created_at
                        """,
                        (rs, rowNum) -> rs.getObject(1, OffsetDateTime.class),
                        accountId,
                        ownerName,
                        iban,
                        currency.name(),
                        initialBalance,
                        riskTier.name()
                );

                if (initialBalance.compareTo(BigDecimal.ZERO) > 0) {
                    UUID equityAccountId = SystemAccounts.equityFunding(currency);
                    String insertLegSql = """
                            INSERT INTO ledger_entries (transfer_id, account_id, entry_type, leg_type, currency, amount)
                            VALUES (NULL, ?, ?, 'OPENING', ?, ?)
                            """;
                    jdbcTemplate.batchUpdate(insertLegSql, List.of(
                            new Object[]{equityAccountId, "DEBIT", currency.name(), initialBalance},
                            new Object[]{accountId, "CREDIT", currency.name(), initialBalance}
                    ));
                }

                return new AccountRecord(
                        accountId,
                        ownerName,
                        iban,
                        currency,
                        initialBalance,
                        riskTier.name(),
                        createdAt != null ? createdAt : OffsetDateTime.now(ZoneOffset.UTC)
                );
            });

            if (created == null) {
                throw new IllegalStateException("Account creation transaction returned null");
            }
            return toAccountResponse(created);
        } catch (DuplicateKeyException ex) {
            throw ApiException.badRequest("DUPLICATE_IBAN", "An account with this IBAN already exists");
        }
    }

    public StatementResponse getStatement(UUID accountId, int limit, int offset) {
        if (limit < 1 || limit > 200) {
            throw ApiException.badRequest("INVALID_LIMIT", "limit must be between 1 and 200");
        }
        if (offset < 0) {
            throw ApiException.badRequest("INVALID_OFFSET", "offset must be >= 0");
        }

        List<AccountRecord> accounts = jdbcTemplate.query(
                """
                SELECT id, owner_name, iban, currency, balance, risk_tier, created_at
                FROM accounts
                WHERE id = ?
                """,
                ACCOUNT_ROW_MAPPER,
                accountId
        );
        if (accounts.isEmpty()) {
            throw ApiException.notFound("ACCOUNT_NOT_FOUND", "Account not found: " + accountId);
        }

        AccountRecord account = accounts.getFirst();
        Long totalEntries = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ledger_entries WHERE account_id = ?",
                Long.class,
                accountId
        );

        List<LedgerEntryItem> entries = jdbcTemplate.query(
                """
                SELECT id, transfer_id, account_id, entry_type, leg_type, currency, amount, created_at
                FROM ledger_entries
                WHERE account_id = ?
                ORDER BY id DESC
                LIMIT ? OFFSET ?
                """,
                LEDGER_ITEM_MAPPER,
                accountId,
                limit,
                offset
        );

        return new StatementResponse(
                toAccountResponse(account),
                entries,
                totalEntries != null ? totalEntries : 0L,
                limit,
                offset
        );
    }

    private static String generateIban(Currency currency, UUID accountId) {
        String hex = accountId.toString().replace("-", "").toUpperCase(Locale.ROOT);
        return currency.ibanCountryPrefix() + "00" + hex.substring(0, 20);
    }

    private static AccountResponse toAccountResponse(AccountRecord record) {
        return new AccountResponse(
                record.id().toString(),
                record.ownerName(),
                record.iban(),
                record.currency().name(),
                MoneyUtil.formatMoney(record.balance()),
                record.riskTier(),
                formatUtc(record.createdAt())
        );
    }

    public static String formatUtc(OffsetDateTime timestamp) {
        OffsetDateTime utc = (timestamp != null ? timestamp : OffsetDateTime.now(ZoneOffset.UTC))
                .withOffsetSameInstant(ZoneOffset.UTC);
        return ISO_UTC.format(utc);
    }
}
