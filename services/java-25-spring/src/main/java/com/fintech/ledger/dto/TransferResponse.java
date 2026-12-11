package com.fintech.ledger.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

public record TransferResponse(
        @JsonProperty("transfer_id") String transferId,
        @JsonProperty("idempotency_key") String idempotencyKey,
        @JsonProperty("from_account_id") String fromAccountId,
        @JsonProperty("to_account_id") String toAccountId,
        @JsonProperty("source_currency") String sourceCurrency,
        @JsonProperty("target_currency") String targetCurrency,
        @JsonProperty("amount") String amount,
        @JsonProperty("fee") String fee,
        @JsonProperty("fx_rate") String fxRate,
        @JsonProperty("target_amount") String targetAmount,
        @JsonProperty("status") String status,
        @JsonProperty("risk_score") int riskScore,
        @JsonProperty("risk_decision") String riskDecision,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        @JsonProperty("reason") String reason,
        @JsonProperty("created_at") String createdAt
) {
}
