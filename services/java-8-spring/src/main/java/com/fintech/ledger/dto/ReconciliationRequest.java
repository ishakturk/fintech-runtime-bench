package com.fintech.ledger.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

public class ReconciliationRequest {

    @JsonProperty("max_entries")
    private Integer maxEntries;

    public Integer getMaxEntries() {
        return maxEntries;
    }

    public void setMaxEntries(Integer maxEntries) {
        this.maxEntries = maxEntries;
    }
}
