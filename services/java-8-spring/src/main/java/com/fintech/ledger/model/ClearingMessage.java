package com.fintech.ledger.model;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

@JsonIgnoreProperties(ignoreUnknown = true)
public class ClearingMessage {

    @JsonProperty("event_id")
    @JsonAlias({"transfer_id", "id", "message_id"})
    private String eventId;

    @JsonProperty("sender_name")
    @JsonAlias({"from_name", "owner_name", "debtor_name"})
    private String senderName;

    @JsonProperty("receiver_name")
    @JsonAlias({"to_name", "creditor_name"})
    private String receiverName;

    @JsonProperty("counterparty_name")
    private String counterpartyName;

    @JsonProperty("sender_iban")
    @JsonAlias({"from_iban", "debtor_iban"})
    private String senderIban;

    @JsonProperty("receiver_iban")
    @JsonAlias({"to_iban", "creditor_iban"})
    private String receiverIban;

    @JsonProperty("source_currency")
    @JsonAlias({"currency"})
    private String sourceCurrency;

    @JsonProperty("target_currency")
    private String targetCurrency;

    @JsonProperty("amount")
    private String amount;

    public String getEventId() {
        return eventId;
    }

    public void setEventId(String eventId) {
        this.eventId = eventId;
    }

    public String getSenderName() {
        return senderName;
    }

    public void setSenderName(String senderName) {
        this.senderName = senderName;
    }

    public String getReceiverName() {
        return receiverName;
    }

    public void setReceiverName(String receiverName) {
        this.receiverName = receiverName;
    }

    public String getCounterpartyName() {
        return counterpartyName;
    }

    public void setCounterpartyName(String counterpartyName) {
        this.counterpartyName = counterpartyName;
    }

    public String getSenderIban() {
        return senderIban;
    }

    public void setSenderIban(String senderIban) {
        this.senderIban = senderIban;
    }

    public String getReceiverIban() {
        return receiverIban;
    }

    public void setReceiverIban(String receiverIban) {
        this.receiverIban = receiverIban;
    }

    public String getSourceCurrency() {
        return sourceCurrency;
    }

    public void setSourceCurrency(String sourceCurrency) {
        this.sourceCurrency = sourceCurrency;
    }

    public String getTargetCurrency() {
        return targetCurrency;
    }

    public void setTargetCurrency(String targetCurrency) {
        this.targetCurrency = targetCurrency;
    }

    public String getAmount() {
        return amount;
    }

    public void setAmount(String amount) {
        this.amount = amount;
    }
}
