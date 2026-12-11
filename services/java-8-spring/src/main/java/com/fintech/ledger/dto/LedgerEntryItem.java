package com.fintech.ledger.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fintech.ledger.model.LedgerEntry;
import com.fintech.ledger.util.MoneyUtil;

public class LedgerEntryItem {

    @JsonProperty("id")
    private final long id;

    @JsonProperty("transfer_id")
    private final String transferId;

    @JsonProperty("account_id")
    private final String accountId;

    @JsonProperty("entry_type")
    private final String entryType;

    @JsonProperty("leg_type")
    private final String legType;

    @JsonProperty("currency")
    private final String currency;

    @JsonProperty("amount")
    private final String amount;

    @JsonProperty("created_at")
    private final String createdAt;

    public LedgerEntryItem(
            long id,
            String transferId,
            String accountId,
            String entryType,
            String legType,
            String currency,
            String amount,
            String createdAt) {
        this.id = id;
        this.transferId = transferId;
        this.accountId = accountId;
        this.entryType = entryType;
        this.legType = legType;
        this.currency = currency;
        this.amount = amount;
        this.createdAt = createdAt;
    }

    public static LedgerEntryItem from(LedgerEntry entry) {
        return new LedgerEntryItem(
                entry.getId(),
                entry.getTransferId() != null ? entry.getTransferId().toString() : null,
                entry.getAccountId().toString(),
                entry.getEntryType(),
                entry.getLegType(),
                entry.getCurrency().name(),
                MoneyUtil.formatAmount(entry.getAmount()),
                MoneyUtil.formatTimestamp(entry.getCreatedAt())
        );
    }

    public long getId() {
        return id;
    }

    public String getTransferId() {
        return transferId;
    }

    public String getAccountId() {
        return accountId;
    }

    public String getEntryType() {
        return entryType;
    }

    public String getLegType() {
        return legType;
    }

    public String getCurrency() {
        return currency;
    }

    public String getAmount() {
        return amount;
    }

    public String getCreatedAt() {
        return createdAt;
    }
}
