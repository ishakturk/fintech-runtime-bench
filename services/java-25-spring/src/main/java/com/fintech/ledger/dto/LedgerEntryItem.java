package com.fintech.ledger.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

public record LedgerEntryItem(
        @JsonProperty("id") long id,
        @JsonProperty("transfer_id") String transferId,
        @JsonProperty("account_id") String accountId,
        @JsonProperty("entry_type") String entryType,
        @JsonProperty("leg_type") String legType,
        @JsonProperty("currency") String currency,
        @JsonProperty("amount") String amount,
        @JsonProperty("created_at") String createdAt
) {
}
