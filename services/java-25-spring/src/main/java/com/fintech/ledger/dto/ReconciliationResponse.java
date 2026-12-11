package com.fintech.ledger.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

public record ReconciliationResponse(
        @JsonProperty("entries_processed") long entriesProcessed,
        @JsonProperty("accounts_checked") long accountsChecked,
        @JsonProperty("all_balanced") boolean allBalanced,
        @JsonProperty("mismatched_accounts") long mismatchedAccounts,
        @JsonProperty("currencies") List<CurrencySummary> currencies,
        @JsonProperty("duration_ms") long durationMs
) {
}
