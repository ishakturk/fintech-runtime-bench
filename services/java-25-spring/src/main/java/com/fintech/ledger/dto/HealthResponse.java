package com.fintech.ledger.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

public record HealthResponse(
        @JsonProperty("status") String status,
        @JsonProperty("runtime") String runtime,
        @JsonProperty("sanctions_loaded") int sanctionsLoaded
) {
}
