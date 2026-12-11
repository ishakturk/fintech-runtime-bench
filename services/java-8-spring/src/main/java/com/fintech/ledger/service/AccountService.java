package com.fintech.ledger.service;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.fintech.ledger.dto.AccountResponse;
import com.fintech.ledger.dto.CreateAccountRequest;
import com.fintech.ledger.dto.LedgerEntryItem;
import com.fintech.ledger.dto.StatementResponse;
import com.fintech.ledger.exception.ApiException;
import com.fintech.ledger.model.Account;
import com.fintech.ledger.model.Currency;
import com.fintech.ledger.model.LedgerEntry;
import com.fintech.ledger.util.MoneyUtil;

@Service
public class AccountService {

    private static final Set<String> VALID_RISK_TIERS = new HashSet<String>(
            Arrays.asList("STANDARD", "HIGH", "VIP")
    );

    public static final RowMapper<Account> ACCOUNT_ROW_MAPPER = new RowMapper<Account>() {
        @Override
        public Account mapRow(ResultSet rs, int rowNum) throws SQLException {
            return new Account(
                    rs.getObject("id", UUID.class),
                    rs.getString("owner_name"),
                    rs.getString("iban"),
                    Currency.parse(rs.getString("currency")),
                    rs.getString("account_type"),
                    MoneyUtil.scaleAmount(rs.getBigDecimal("balance")),
                    rs.getString("risk_tier"),
                    rs.getObject("created_at", OffsetDateTime.class)
            );
        }
    };

    public static final RowMapper<LedgerEntry> LEDGER_ENTRY_ROW_MAPPER = new RowMapper<LedgerEntry>() {
        @Override
        public LedgerEntry mapRow(ResultSet rs, int rowNum) throws SQLException {
            return new LedgerEntry(
                    rs.getLong("id"),
                    rs.getObject("transfer_id", UUID.class),
                    rs.getObject("account_id", UUID.class),
                    rs.getString("entry_type"),
                    rs.getString("leg_type"),
                    Currency.parse(rs.getString("currency")),
                    MoneyUtil.scaleAmount(rs.getBigDecimal("amount")),
                    rs.getObject("created_at", OffsetDateTime.class)
            );
        }
    };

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

        String ownerName = request.getOwnerName() != null ? request.getOwnerName().trim() : "";
        if (ownerName.isEmpty() || ownerName.length() > 160) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_OWNER_NAME",
                    "owner_name must be between 1 and 160 characters"
            );
        }

        Currency currency = Currency.parse(request.getCurrency());
        if (currency == null) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_CURRENCY",
                    "currency must be one of USD, EUR, GBP, TRY"
            );
        }

        BigDecimal initialBalance = MoneyUtil.parseAmount(request.getInitialBalance());
        if (initialBalance == null || initialBalance.compareTo(BigDecimal.ZERO) < 0) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_INITIAL_BALANCE",
                    "initial_balance must be a non-negative decimal string with up to 2 decimal places"
            );
        }

        String riskTier = request.getRiskTier() == null || request.getRiskTier().trim().isEmpty()
                ? "STANDARD"
                : request.getRiskTier().trim().toUpperCase();
        if (!VALID_RISK_TIERS.contains(riskTier)) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_RISK_TIER",
                    "risk_tier must be one of STANDARD, HIGH, VIP"
            );
        }

        UUID accountId = UUID.randomUUID();
        String iban;
        if (request.getIban() == null || request.getIban().trim().isEmpty()) {
            iban = MoneyUtil.generateIban(currency, accountId);
        } else {
            iban = request.getIban().trim();
            if (iban.length() > 34) {
                throw new ApiException(
                        HttpStatus.BAD_REQUEST,
                        "INVALID_IBAN",
                        "iban must be at most 34 characters"
                );
            }
        }

        final String finalOwnerName = ownerName;
        final String finalIban = iban;
        final Currency finalCurrency = currency;
        final BigDecimal finalInitialBalance = initialBalance;
        final String finalRiskTier = riskTier;
        final OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);

        try {
            Account created = transactionTemplate.execute(status -> {
                jdbcTemplate.update(
                        "INSERT INTO accounts (id, owner_name, iban, currency, account_type, balance, risk_tier, created_at, updated_at) "
                                + "VALUES (?, ?, ?, ?, 'CUSTOMER', ?, ?, ?, ?)",
                        accountId,
                        finalOwnerName,
                        finalIban,
                        finalCurrency.name(),
                        finalInitialBalance,
                        finalRiskTier,
                        now,
                        now
                );

                if (finalInitialBalance.compareTo(BigDecimal.ZERO) > 0) {
                    jdbcTemplate.update(
                            "INSERT INTO ledger_entries (transfer_id, account_id, entry_type, leg_type, currency, amount, created_at) "
                                    + "VALUES (NULL, ?, 'DEBIT', 'OPENING', ?, ?, ?)",
                            finalCurrency.getEquityFundingAccountId(),
                            finalCurrency.name(),
                            finalInitialBalance,
                            now
                    );
                    jdbcTemplate.update(
                            "INSERT INTO ledger_entries (transfer_id, account_id, entry_type, leg_type, currency, amount, created_at) "
                                    + "VALUES (NULL, ?, 'CREDIT', 'OPENING', ?, ?, ?)",
                            accountId,
                            finalCurrency.name(),
                            finalInitialBalance,
                            now
                    );
                }

                return new Account(
                        accountId,
                        finalOwnerName,
                        finalIban,
                        finalCurrency,
                        "CUSTOMER",
                        finalInitialBalance,
                        finalRiskTier,
                        now
                );
            });

            return AccountResponse.from(created);
        } catch (DuplicateKeyException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "DUPLICATE_IBAN", "An account with this IBAN already exists");
        }
    }

    public StatementResponse getStatement(UUID accountId, int limit, int offset) {
        if (limit < 1 || limit > 200) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_LIMIT", "limit must be between 1 and 200");
        }
        if (offset < 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_OFFSET", "offset must be >= 0");
        }

        List<Account> accounts = jdbcTemplate.query(
                "SELECT id, owner_name, iban, currency, account_type, balance, risk_tier, created_at "
                        + "FROM accounts WHERE id = ?",
                ACCOUNT_ROW_MAPPER,
                accountId
        );
        if (accounts.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "ACCOUNT_NOT_FOUND", "Account not found: " + accountId);
        }
        Account account = accounts.get(0);

        Long totalCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ledger_entries WHERE account_id = ?",
                Long.class,
                accountId
        );
        long total = totalCount != null ? totalCount.longValue() : 0L;

        List<LedgerEntry> entries = jdbcTemplate.query(
                "SELECT id, transfer_id, account_id, entry_type, leg_type, currency, amount, created_at "
                        + "FROM ledger_entries WHERE account_id = ? ORDER BY id DESC LIMIT ? OFFSET ?",
                LEDGER_ENTRY_ROW_MAPPER,
                accountId,
                Integer.valueOf(limit),
                Integer.valueOf(offset)
        );

        List<LedgerEntryItem> items = new ArrayList<LedgerEntryItem>(entries.size());
        for (LedgerEntry entry : entries) {
            items.add(LedgerEntryItem.from(entry));
        }

        return new StatementResponse(AccountResponse.from(account), items, total, limit, offset);
    }
}
