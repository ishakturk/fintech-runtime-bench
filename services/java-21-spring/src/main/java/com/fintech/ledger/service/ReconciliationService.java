package com.fintech.ledger.service;

import com.fintech.ledger.dto.CurrencySummary;
import com.fintech.ledger.dto.ReconciliationResponse;
import com.fintech.ledger.exception.ApiException;
import com.fintech.ledger.model.AccountRow;
import com.fintech.ledger.model.Currency;
import com.fintech.ledger.model.LedgerEntryRow;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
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

    private static final class CurrencyAccumulator {
        BigDecimal totalDebits = MoneyFormat.ZERO;
        BigDecimal totalCredits = MoneyFormat.ZERO;
        long entryCount = 0L;
    }

    private final JdbcTemplate jdbcTemplate;

    public ReconciliationService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public ReconciliationResponse runReconciliation(Integer requestedMaxEntries) {
        int maxEntries = (requestedMaxEntries != null) ? requestedMaxEntries : DEFAULT_MAX_ENTRIES;
        if (maxEntries < 1 || maxEntries > MAX_ALLOWED_ENTRIES) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_MAX_ENTRIES",
                    "max_entries must be between 1 and " + MAX_ALLOWED_ENTRIES
            );
        }

        long startNanos = System.nanoTime();

        // 1. Load all CUSTOMER accounts into memory
        List<AccountRow> customerAccounts = jdbcTemplate.query(
                """
                SELECT id, owner_name, iban, currency, account_type, balance, risk_tier, created_at
                FROM accounts
                WHERE account_type = 'CUSTOMER'
                """,
                AccountService.ACCOUNT_ROW_MAPPER
        );

        // 2. Load ledger_entries (up to max_entries) into Java records in memory
        List<LedgerEntryRow> ledgerEntries = jdbcTemplate.query(
                """
                SELECT id, transfer_id, account_id, entry_type, leg_type, currency, amount, created_at
                FROM ledger_entries
                ORDER BY id ASC
                LIMIT ?
                """,
                AccountService.LEDGER_ROW_MAPPER,
                maxEntries
        );

        // 3. Aggregate per-currency totals and per-account balances in Java memory
        EnumMap<Currency, CurrencyAccumulator> currencyMap = new EnumMap<>(Currency.class);
        Map<UUID, BigDecimal> computedBalances = new HashMap<>(Math.max(16, customerAccounts.size() * 2));

        for (LedgerEntryRow entry : ledgerEntries) {
            CurrencyAccumulator acc = currencyMap.computeIfAbsent(entry.currency(), k -> new CurrencyAccumulator());
            acc.entryCount++;

            BigDecimal amt = entry.amount();
            if ("DEBIT".equals(entry.entryType())) {
                acc.totalDebits = acc.totalDebits.add(amt);
                computedBalances.merge(entry.accountId(), amt.negate(), BigDecimal::add);
            } else {
                acc.totalCredits = acc.totalCredits.add(amt);
                computedBalances.merge(entry.accountId(), amt, BigDecimal::add);
            }
        }

        // 4. Verify customer account stored balance vs computed ledger balance
        int mismatchedAccounts = 0;
        for (AccountRow account : customerAccounts) {
            BigDecimal computed = MoneyFormat.scaleMoney(computedBalances.getOrDefault(account.id(), MoneyFormat.ZERO));
            BigDecimal stored = MoneyFormat.scaleMoney(account.balance());
            if (computed.compareTo(stored) != 0) {
                mismatchedAccounts++;
            }
        }

        boolean allCurrenciesBalanced = true;
        List<CurrencySummary> currencySummaries = new ArrayList<>(currencyMap.size());
        for (Map.Entry<Currency, CurrencyAccumulator> e : currencyMap.entrySet()) {
            CurrencyAccumulator acc = e.getValue();
            BigDecimal debits = MoneyFormat.scaleMoney(acc.totalDebits);
            BigDecimal credits = MoneyFormat.scaleMoney(acc.totalCredits);
            boolean balanced = debits.compareTo(credits) == 0;
            if (!balanced) {
                allCurrenciesBalanced = false;
            }
            currencySummaries.add(new CurrencySummary(
                    e.getKey().name(),
                    MoneyFormat.formatMoney(debits),
                    MoneyFormat.formatMoney(credits),
                    balanced,
                    acc.entryCount
            ));
        }

        boolean allBalanced = allCurrenciesBalanced && mismatchedAccounts == 0;
        long durationMs = (System.nanoTime() - startNanos) / 1_000_000L;

        return new ReconciliationResponse(
                ledgerEntries.size(),
                customerAccounts.size(),
                allBalanced,
                mismatchedAccounts,
                currencySummaries,
                durationMs
        );
    }
}
