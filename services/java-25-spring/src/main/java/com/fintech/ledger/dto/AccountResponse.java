package com.fintech.ledger.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

public record AccountResponse(
        @JsonProperty("id") String id,
        @JsonProperty("owner_name") String ownerName,
        @JsonProperty("iban") String iban,
        @JsonProperty("currency") String currency,
        @JsonProperty("balance") String balance,
        @JsonProperty("risk_tier") String riskTier,
        @JsonProperty("created_at") String createdAt
) {
}
