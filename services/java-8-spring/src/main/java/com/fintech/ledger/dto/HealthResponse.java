package com.fintech.ledger.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

public class HealthResponse {

    @JsonProperty("status")
    private final String status;

    @JsonProperty("runtime")
    private final String runtime;

    @JsonProperty("sanctions_loaded")
    private final int sanctionsLoaded;

    public HealthResponse(String status, String runtime, int sanctionsLoaded) {
        this.status = status;
        this.runtime = runtime;
        this.sanctionsLoaded = sanctionsLoaded;
    }

    public String getStatus() {
        return status;
    }

    public String getRuntime() {
        return runtime;
    }

    public int getSanctionsLoaded() {
        return sanctionsLoaded;
    }
}
