package com.fintech.ledger.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

public class TransferResponse {

    @JsonProperty("transfer_id")
    private final String transferId;

    @JsonProperty("idempotency_key")
    private final String idempotencyKey;

    @JsonProperty("from_account_id")
    private final String fromAccountId;

    @JsonProperty("to_account_id")
    private final String toAccountId;

    @JsonProperty("source_currency")
    private final String sourceCurrency;

    @JsonProperty("target_currency")
    private final String targetCurrency;

    @JsonProperty("amount")
    private final String amount;

    @JsonProperty("fee")
    private final String fee;

    @JsonProperty("fx_rate")
    private final String fxRate;

    @JsonProperty("target_amount")
    private final String targetAmount;

    @JsonProperty("status")
    private final String status;

    @JsonProperty("risk_score")
    private final int riskScore;

    @JsonProperty("risk_decision")
    private final String riskDecision;

    @JsonProperty("reason")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private final String reason;

    @JsonProperty("created_at")
    private final String createdAt;

    public TransferResponse(
            String transferId,
            String idempotencyKey,
            String fromAccountId,
            String toAccountId,
            String sourceCurrency,
            String targetCurrency,
            String amount,
            String fee,
            String fxRate,
            String targetAmount,
            String status,
            int riskScore,
            String riskDecision,
            String reason,
            String createdAt) {
        this.transferId = transferId;
        this.idempotencyKey = idempotencyKey;
        this.fromAccountId = fromAccountId;
        this.toAccountId = toAccountId;
        this.sourceCurrency = sourceCurrency;
        this.targetCurrency = targetCurrency;
        this.amount = amount;
        this.fee = fee;
        this.fxRate = fxRate;
        this.targetAmount = targetAmount;
        this.status = status;
        this.riskScore = riskScore;
        this.riskDecision = riskDecision;
        this.reason = reason;
        this.createdAt = createdAt;
    }

    public String getTransferId() {
        return transferId;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public String getFromAccountId() {
        return fromAccountId;
    }

    public String getToAccountId() {
        return toAccountId;
    }

    public String getSourceCurrency() {
        return sourceCurrency;
    }

    public String getTargetCurrency() {
        return targetCurrency;
    }

    public String getAmount() {
        return amount;
    }

    public String getFee() {
        return fee;
    }

    public String getFxRate() {
        return fxRate;
    }

    public String getTargetAmount() {
        return targetAmount;
    }

    public String getStatus() {
        return status;
    }

    public int getRiskScore() {
        return riskScore;
    }

    public String getRiskDecision() {
        return riskDecision;
    }

    public String getReason() {
        return reason;
    }

    public String getCreatedAt() {
        return createdAt;
    }
}
