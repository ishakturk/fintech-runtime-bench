package com.fintech.ledger.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fintech.ledger.model.Account;
import com.fintech.ledger.util.MoneyUtil;

public class AccountResponse {

    @JsonProperty("id")
    private final String id;

    @JsonProperty("owner_name")
    private final String ownerName;

    @JsonProperty("iban")
    private final String iban;

    @JsonProperty("currency")
    private final String currency;

    @JsonProperty("balance")
    private final String balance;

    @JsonProperty("risk_tier")
    private final String riskTier;

    @JsonProperty("created_at")
    private final String createdAt;

    public AccountResponse(
            String id,
            String ownerName,
            String iban,
            String currency,
            String balance,
            String riskTier,
            String createdAt) {
        this.id = id;
        this.ownerName = ownerName;
        this.iban = iban;
        this.currency = currency;
        this.balance = balance;
        this.riskTier = riskTier;
        this.createdAt = createdAt;
    }

    public static AccountResponse from(Account account) {
        return new AccountResponse(
                account.getId().toString(),
                account.getOwnerName(),
                account.getIban(),
                account.getCurrency().name(),
                MoneyUtil.formatAmount(account.getBalance()),
                account.getRiskTier(),
                MoneyUtil.formatTimestamp(account.getCreatedAt())
        );
    }

    public String getId() {
        return id;
    }

    public String getOwnerName() {
        return ownerName;
    }

    public String getIban() {
        return iban;
    }

    public String getCurrency() {
        return currency;
    }

    public String getBalance() {
        return balance;
    }

    public String getRiskTier() {
        return riskTier;
    }

    public String getCreatedAt() {
        return createdAt;
    }
}
