package com.fintech.ledger.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

public record CreateTransferRequest(
        @JsonProperty("from_account_id") String fromAccountId,
        @JsonProperty("to_account_id") String toAccountId,
        @JsonProperty("amount") String amount,
        @JsonProperty("counterparty_name") String counterpartyName,
        @JsonProperty("description") String description
) {
}
