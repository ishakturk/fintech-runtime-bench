package com.fintech.ledger.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

public record ReconciliationRequest(
        @JsonProperty("max_entries") Integer maxEntries
) {
}
