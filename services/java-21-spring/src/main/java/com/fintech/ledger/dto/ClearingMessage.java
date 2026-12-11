package com.fintech.ledger.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

@JsonIgnoreProperties(ignoreUnknown = true)
public record ClearingMessage(
        @JsonProperty("event_id") String eventId,
        @JsonProperty("transfer_id") String transferId,
        @JsonProperty("from_name") String fromName,
        @JsonProperty("sender_name") String senderName,
        @JsonProperty("to_name") String toName,
        @JsonProperty("receiver_name") String receiverName,
        @JsonProperty("counterparty_name") String counterpartyName,
        @JsonProperty("from_iban") String fromIban,
        @JsonProperty("sender_iban") String senderIban,
        @JsonProperty("to_iban") String toIban,
        @JsonProperty("receiver_iban") String receiverIban,
        @JsonProperty("source_currency") String sourceCurrency,
        @JsonProperty("target_currency") String targetCurrency,
        @JsonProperty("currency") String currency,
        @JsonProperty("amount") String amount
) {}
