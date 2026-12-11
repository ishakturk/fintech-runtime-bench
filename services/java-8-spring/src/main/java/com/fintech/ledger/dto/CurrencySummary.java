package com.fintech.ledger.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

public class CurrencySummary {

    @JsonProperty("currency")
    private final String currency;

    @JsonProperty("total_debits")
    private final String totalDebits;

    @JsonProperty("total_credits")
    private final String totalCredits;

    @JsonProperty("balanced")
    private final boolean balanced;

    @JsonProperty("entry_count")
    private final long entryCount;

    public CurrencySummary(
            String currency,
            String totalDebits,
            String totalCredits,
            boolean balanced,
            long entryCount) {
        this.currency = currency;
        this.totalDebits = totalDebits;
        this.totalCredits = totalCredits;
        this.balanced = balanced;
        this.entryCount = entryCount;
    }

    public String getCurrency() {
        return currency;
    }

    public String getTotalDebits() {
        return totalDebits;
    }

    public String getTotalCredits() {
        return totalCredits;
    }

    public boolean isBalanced() {
        return balanced;
    }

    public long getEntryCount() {
        return entryCount;
    }
}
