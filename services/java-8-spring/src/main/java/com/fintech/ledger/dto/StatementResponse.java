package com.fintech.ledger.dto;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonProperty;

public class StatementResponse {

    @JsonProperty("account")
    private final AccountResponse account;

    @JsonProperty("entries")
    private final List<LedgerEntryItem> entries;

    @JsonProperty("total_entries")
    private final long totalEntries;

    @JsonProperty("limit")
    private final int limit;

    @JsonProperty("offset")
    private final int offset;

    public StatementResponse(
            AccountResponse account,
            List<LedgerEntryItem> entries,
            long totalEntries,
            int limit,
            int offset) {
        this.account = account;
        this.entries = entries;
        this.totalEntries = totalEntries;
        this.limit = limit;
        this.offset = offset;
    }

    public AccountResponse getAccount() {
        return account;
    }

    public List<LedgerEntryItem> getEntries() {
        return entries;
    }

    public long getTotalEntries() {
        return totalEntries;
    }

    public int getLimit() {
        return limit;
    }

    public int getOffset() {
        return offset;
    }
}
