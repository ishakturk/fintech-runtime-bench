package com.fintech.ledger.service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.fintech.ledger.dto.CurrencySummary;
import com.fintech.ledger.dto.ReconciliationResponse;
import com.fintech.ledger.exception.ApiException;
import com.fintech.ledger.model.Account;
import com.fintech.ledger.model.Currency;
import com.fintech.ledger.model.LedgerEntry;
import com.fintech.ledger.util.MoneyUtil;

@Service
public class ReconciliationService {

    public static final int DEFAULT_MAX_ENTRIES = 200000;
    public static final int MIN_ENTRIES = 1;
    public static final int MAX_ENTRIES_LIMIT = 500000;

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate repeatableReadTxTemplate;

    public ReconciliationService(JdbcTemplate jdbcTemplate, PlatformTransactionManager transactionManager) {
        this.jdbcTemplate = jdbcTemplate;
        this.repeatableReadTxTemplate = new TransactionTemplate(transactionManager);
        this.repeatableReadTxTemplate.setReadOnly(true);
        this.repeatableReadTxTemplate.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    public ReconciliationResponse runReconciliation(Integer requestedMaxEntries) {
        int maxEntries = requestedMaxEntries != null ? requestedMaxEntries.intValue() : DEFAULT_MAX_ENTRIES;
        if (maxEntries < MIN_ENTRIES || maxEntries > MAX_ENTRIES_LIMIT) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_MAX_ENTRIES",
                    "max_entries must be between " + MIN_ENTRIES + " and " + MAX_ENTRIES_LIMIT
            );
        }

        long startNanos = System.nanoTime();

        // Read both accounts and ledger entries inside a single REPEATABLE READ snapshot
        // so concurrent writes cannot skew the in-memory reconciliation graph.
        SnapshotData snapshot = repeatableReadTxTemplate.execute(status -> {
            List<Account> customerAccounts = jdbcTemplate.query(
                    "SELECT id, owner_name, iban, currency, account_type, balance, risk_tier, created_at "
                            + "FROM accounts WHERE account_type = 'CUSTOMER'",
                    AccountService.ACCOUNT_ROW_MAPPER
            );

            List<LedgerEntry> ledgerEntries = jdbcTemplate.query(
                    "SELECT id, transfer_id, account_id, entry_type, leg_type, currency, amount, created_at "
                            + "FROM ledger_entries ORDER BY id ASC LIMIT ?",
                    AccountService.LEDGER_ENTRY_ROW_MAPPER,
                    Integer.valueOf(maxEntries)
            );

            return new SnapshotData(customerAccounts, ledgerEntries);
        });

        List<Account> customerAccounts = snapshot.customerAccounts;
        List<LedgerEntry> ledgerEntries = snapshot.ledgerEntries;

        // Perform full aggregation strictly in Java application memory
        Map<Currency, BigDecimal> debitsByCurrency = new EnumMap<Currency, BigDecimal>(Currency.class);
        Map<Currency, BigDecimal> creditsByCurrency = new EnumMap<Currency, BigDecimal>(Currency.class);
        Map<Currency, Long> countsByCurrency = new EnumMap<Currency, Long>(Currency.class);
        for (Currency c : Currency.values()) {
            debitsByCurrency.put(c, MoneyUtil.ZERO);
            creditsByCurrency.put(c, MoneyUtil.ZERO);
            countsByCurrency.put(c, Long.valueOf(0L));
        }

        Map<UUID, BigDecimal> computedBalanceByAccount = new HashMap<UUID, BigDecimal>(
                Math.max(16, (int) (customerAccounts.size() / 0.75f) + 1)
        );
        for (Account account : customerAccounts) {
            computedBalanceByAccount.put(account.getId(), MoneyUtil.ZERO);
        }

        for (LedgerEntry entry : ledgerEntries) {
            Currency currency = entry.getCurrency();
            BigDecimal amt = entry.getAmount();
            UUID accountId = entry.getAccountId();

            countsByCurrency.put(currency, Long.valueOf(countsByCurrency.get(currency).longValue() + 1L));

            if ("DEBIT".equals(entry.getEntryType())) {
                debitsByCurrency.put(currency, debitsByCurrency.get(currency).add(amt));
                BigDecimal currentBal = computedBalanceByAccount.get(accountId);
                if (currentBal != null) {
                    computedBalanceByAccount.put(accountId, currentBal.subtract(amt));
                }
            } else {
                creditsByCurrency.put(currency, creditsByCurrency.get(currency).add(amt));
                BigDecimal currentBal = computedBalanceByAccount.get(accountId);
                if (currentBal != null) {
                    computedBalanceByAccount.put(accountId, currentBal.add(amt));
                }
            }
        }

        int mismatchedAccounts = 0;
        for (Account account : customerAccounts) {
            BigDecimal computed = MoneyUtil.scaleAmount(computedBalanceByAccount.get(account.getId()));
            BigDecimal stored = MoneyUtil.scaleAmount(account.getBalance());
            if (computed.compareTo(stored) != 0) {
                mismatchedAccounts++;
            }
        }

        boolean allCurrenciesBalanced = true;
        List<CurrencySummary> currencySummaries = new ArrayList<CurrencySummary>(Currency.values().length);
        for (Currency c : Currency.values()) {
            BigDecimal debits = MoneyUtil.scaleAmount(debitsByCurrency.get(c));
            BigDecimal credits = MoneyUtil.scaleAmount(creditsByCurrency.get(c));
            long count = countsByCurrency.get(c).longValue();
            boolean balanced = debits.compareTo(credits) == 0;
            if (!balanced) {
                allCurrenciesBalanced = false;
            }
            currencySummaries.add(new CurrencySummary(
                    c.name(),
                    MoneyUtil.formatAmount(debits),
                    MoneyUtil.formatAmount(credits),
                    balanced,
                    count
            ));
        }

        boolean allBalanced = allCurrenciesBalanced && mismatchedAccounts == 0;
        long durationMs = (System.nanoTime() - startNanos) / 1000000L;

        return new ReconciliationResponse(
                ledgerEntries.size(),
                customerAccounts.size(),
                allBalanced,
                mismatchedAccounts,
                currencySummaries,
                durationMs
        );
    }

    private static final class SnapshotData {
        final List<Account> customerAccounts;
        final List<LedgerEntry> ledgerEntries;

        SnapshotData(List<Account> customerAccounts, List<LedgerEntry> ledgerEntries) {
            this.customerAccounts = customerAccounts;
            this.ledgerEntries = ledgerEntries;
        }
    }
}
