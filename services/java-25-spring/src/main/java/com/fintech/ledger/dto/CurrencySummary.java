package com.fintech.ledger.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

public record CurrencySummary(
        @JsonProperty("currency") String currency,
        @JsonProperty("total_debits") String totalDebits,
        @JsonProperty("total_credits") String totalCredits,
        @JsonProperty("balanced") boolean balanced,
        @JsonProperty("entry_count") long entryCount
) {
}
