package com.fintech.ledger.model;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

public class Account {

    private final UUID id;
    private final String ownerName;
    private final String iban;
    private final Currency currency;
    private final String accountType;
    private final BigDecimal balance;
    private final String riskTier;
    private final OffsetDateTime createdAt;

    public Account(
            UUID id,
            String ownerName,
            String iban,
            Currency currency,
            String accountType,
            BigDecimal balance,
            String riskTier,
            OffsetDateTime createdAt) {
        this.id = id;
        this.ownerName = ownerName;
        this.iban = iban;
        this.currency = currency;
        this.accountType = accountType;
        this.balance = balance;
        this.riskTier = riskTier;
        this.createdAt = createdAt;
    }

    public UUID getId() {
        return id;
    }

    public String getOwnerName() {
        return ownerName;
    }

    public String getIban() {
        return iban;
    }

    public Currency getCurrency() {
        return currency;
    }

    public String getAccountType() {
        return accountType;
    }

    public BigDecimal getBalance() {
        return balance;
    }

    public String getRiskTier() {
        return riskTier;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }
}
