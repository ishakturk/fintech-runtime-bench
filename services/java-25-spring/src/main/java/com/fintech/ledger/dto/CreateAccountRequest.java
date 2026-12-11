package com.fintech.ledger.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

public record CreateAccountRequest(
        @JsonProperty("owner_name") String ownerName,
        @JsonProperty("iban") String iban,
        @JsonProperty("currency") String currency,
        @JsonProperty("initial_balance") String initialBalance,
        @JsonProperty("risk_tier") String riskTier
) {
}
