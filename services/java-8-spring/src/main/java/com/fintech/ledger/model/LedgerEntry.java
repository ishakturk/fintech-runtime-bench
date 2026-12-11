package com.fintech.ledger.model;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

public class LedgerEntry {

    private final long id;
    private final UUID transferId;
    private final UUID accountId;
    private final String entryType;
    private final String legType;
    private final Currency currency;
    private final BigDecimal amount;
    private final OffsetDateTime createdAt;

    public LedgerEntry(
            long id,
            UUID transferId,
            UUID accountId,
            String entryType,
            String legType,
            Currency currency,
            BigDecimal amount,
            OffsetDateTime createdAt) {
        this.id = id;
        this.transferId = transferId;
        this.accountId = accountId;
        this.entryType = entryType;
        this.legType = legType;
        this.currency = currency;
        this.amount = amount;
        this.createdAt = createdAt;
    }

    public long getId() {
        return id;
    }

    public UUID getTransferId() {
        return transferId;
    }

    public UUID getAccountId() {
        return accountId;
    }

    public String getEntryType() {
        return entryType;
    }

    public String getLegType() {
        return legType;
    }

    public Currency getCurrency() {
        return currency;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }
}
