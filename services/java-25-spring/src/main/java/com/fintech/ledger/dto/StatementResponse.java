package com.fintech.ledger.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

public record StatementResponse(
        @JsonProperty("account") AccountResponse account,
        @JsonProperty("entries") List<LedgerEntryItem> entries,
        @JsonProperty("total_entries") long totalEntries,
        @JsonProperty("limit") int limit,
        @JsonProperty("offset") int offset
) {
}
