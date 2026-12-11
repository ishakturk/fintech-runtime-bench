package com.fintech.ledger.service;

import com.fintech.ledger.domain.Currency;
import com.fintech.ledger.domain.LedgerEntryRecord;
import com.fintech.ledger.domain.MoneyUtil;
import com.fintech.ledger.dto.CurrencySummary;
import com.fintech.ledger.dto.ReconciliationResponse;
import com.fintech.ledger.exception.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class ReconciliationService {

    public static final int DEFAULT_MAX_ENTRIES = 200_000;
    public static final int MAX_ALLOWED_ENTRIES = 500_000;

    private final JdbcTemplate jdbcTemplate;

    public ReconciliationService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public ReconciliationResponse run(Integer requestedMaxEntries) {
        int maxEntries = requestedMaxEntries != null ? requestedMaxEntries : DEFAULT_MAX_ENTRIES;
        if (maxEntries < 1 || maxEntries > MAX_ALLOWED_ENTRIES) {
            throw ApiException.badRequest("INVALID_MAX_ENTRIES",
                    "max_entries must be between 1 and " + MAX_ALLOWED_ENTRIES);
        }

        long startNanos = System.nanoTime();

        // 1. Load all CUSTOMER accounts into memory
        List<CustomerBalanceSnapshot> customerAccounts = jdbcTemplate.query(
                """
                SELECT id, currency, balance
                FROM accounts
                WHERE account_type = 'CUSTOMER'
                """,
                (rs, rowNum) -> new CustomerBalanceSnapshot(
                        rs.getObject("id", UUID.class),
                        Currency.fromString(rs.getString("currency")),
                        MoneyUtil.scaleMoney(rs.getBigDecimal("balance"))
                )
        );

        // 2. Load up to max_entries ledger_entries into memory as domain objects
        List<LedgerEntryRecord> entries = jdbcTemplate.query(
                """
                SELECT id, transfer_id, account_id, entry_type, leg_type, currency, amount, created_at
                FROM ledger_entries
                ORDER BY id ASC
                LIMIT ?
                """,
                (rs, rowNum) -> new LedgerEntryRecord(
                        rs.getLong("id"),
                        rs.getObject("transfer_id", UUID.class),
                        rs.getObject("account_id", UUID.class),
                        rs.getString("entry_type"),
                        rs.getString("leg_type"),
                        Currency.fromString(rs.getString("currency")),
                        MoneyUtil.scaleMoney(rs.getBigDecimal("amount")),
                        rs.getObject("created_at", OffsetDateTime.class)
                ),
                maxEntries
        );

        // 3. Aggregate strictly in application memory
        Map<UUID, BigDecimal> computedCustomerBalances = new HashMap<>(Math.max(16, customerAccounts.size() * 2));
        for (CustomerBalanceSnapshot account : customerAccounts) {
            computedCustomerBalances.put(account.accountId(), MoneyUtil.ZERO);
        }

        EnumMap<Currency, CurrencyAccumulator> currencyStats = new EnumMap<>(Currency.class);
        for (Currency c : Currency.values()) {
            currencyStats.put(c, new CurrencyAccumulator());
        }

        for (LedgerEntryRecord entry : entries) {
            CurrencyAccumulator acc = currencyStats.get(entry.currency());
            boolean isCredit = "CREDIT".equals(entry.entryType());
            if (isCredit) {
                acc.totalCredits = acc.totalCredits.add(entry.amount());
            } else {
                acc.totalDebits = acc.totalDebits.add(entry.amount());
            }
            acc.entryCount++;

            BigDecimal currentBalance = computedCustomerBalances.get(entry.accountId());
            if (currentBalance != null) {
                computedCustomerBalances.put(
                        entry.accountId(),
                        isCredit ? currentBalance.add(entry.amount()) : currentBalance.subtract(entry.amount())
                );
            }
        }

        List<CurrencySummary> currencySummaries = new ArrayList<>(Currency.values().length);
        boolean allCurrenciesBalanced = true;
        for (Currency c : Currency.values()) {
            CurrencyAccumulator acc = currencyStats.get(c);
            if (acc.entryCount == 0) {
                continue;
            }
            boolean balanced = acc.totalDebits.compareTo(acc.totalCredits) == 0;
            if (!balanced) {
                allCurrenciesBalanced = false;
            }
            currencySummaries.add(new CurrencySummary(
                    c.name(),
                    MoneyUtil.formatMoney(acc.totalDebits),
                    MoneyUtil.formatMoney(acc.totalCredits),
                    balanced,
                    acc.entryCount
            ));
        }

        long mismatchedAccounts = 0L;
        for (CustomerBalanceSnapshot account : customerAccounts) {
            BigDecimal computed = computedCustomerBalances.getOrDefault(account.accountId(), MoneyUtil.ZERO);
            if (computed.compareTo(account.storedBalance()) != 0) {
                mismatchedAccounts++;
            }
        }

        boolean allBalanced = allCurrenciesBalanced && mismatchedAccounts == 0L;
        long durationMs = (System.nanoTime() - startNanos) / 1_000_000L;

        return new ReconciliationResponse(
                entries.size(),
                customerAccounts.size(),
                allBalanced,
                mismatchedAccounts,
                currencySummaries,
                durationMs
        );
    }

    private record CustomerBalanceSnapshot(UUID accountId, Currency currency, BigDecimal storedBalance) {
    }

    private static final class CurrencyAccumulator {
        BigDecimal totalDebits = MoneyUtil.ZERO;
        BigDecimal totalCredits = MoneyUtil.ZERO;
        long entryCount = 0L;
    }
}
