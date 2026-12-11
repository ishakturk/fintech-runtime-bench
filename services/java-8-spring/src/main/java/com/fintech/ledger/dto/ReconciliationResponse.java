package com.fintech.ledger.dto;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonProperty;

public class ReconciliationResponse {

    @JsonProperty("entries_processed")
    private final int entriesProcessed;

    @JsonProperty("accounts_checked")
    private final int accountsChecked;

    @JsonProperty("all_balanced")
    private final boolean allBalanced;

    @JsonProperty("mismatched_accounts")
    private final int mismatchedAccounts;

    @JsonProperty("currencies")
    private final List<CurrencySummary> currencies;

    @JsonProperty("duration_ms")
    private final long durationMs;

    public ReconciliationResponse(
            int entriesProcessed,
            int accountsChecked,
            boolean allBalanced,
            int mismatchedAccounts,
            List<CurrencySummary> currencies,
            long durationMs) {
        this.entriesProcessed = entriesProcessed;
        this.accountsChecked = accountsChecked;
        this.allBalanced = allBalanced;
        this.mismatchedAccounts = mismatchedAccounts;
        this.currencies = currencies;
        this.durationMs = durationMs;
    }

    public int getEntriesProcessed() {
        return entriesProcessed;
    }

    public int getAccountsChecked() {
        return accountsChecked;
    }

    public boolean isAllBalanced() {
        return allBalanced;
    }

    public int getMismatchedAccounts() {
        return mismatchedAccounts;
    }

    public List<CurrencySummary> getCurrencies() {
        return currencies;
    }

    public long getDurationMs() {
        return durationMs;
    }
}
