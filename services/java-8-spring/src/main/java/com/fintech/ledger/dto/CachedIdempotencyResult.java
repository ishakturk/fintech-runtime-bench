package com.fintech.ledger.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

public class CachedIdempotencyResult {

    @JsonProperty("status")
    private final int status;

    @JsonProperty("body")
    private final String body;

    @JsonCreator
    public CachedIdempotencyResult(
            @JsonProperty("status") int status,
            @JsonProperty("body") String body) {
        this.status = status;
        this.body = body;
    }

    public int getStatus() {
        return status;
    }

    public String getBody() {
        return body;
    }
}
