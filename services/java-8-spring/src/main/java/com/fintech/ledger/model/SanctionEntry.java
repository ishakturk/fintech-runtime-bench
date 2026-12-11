package com.fintech.ledger.model;

public class SanctionEntry {

    private final String entityId;
    private final String normalizedName;
    private final String ibanPrefix;
    private final String countryCode;
    private final int riskWeight;

    public SanctionEntry(
            String entityId,
            String normalizedName,
            String ibanPrefix,
            String countryCode,
            int riskWeight) {
        this.entityId = entityId;
        this.normalizedName = normalizedName;
        this.ibanPrefix = ibanPrefix;
        this.countryCode = countryCode;
        this.riskWeight = riskWeight;
    }

    public String getEntityId() {
        return entityId;
    }

    public String getNormalizedName() {
        return normalizedName;
    }

    public String getIbanPrefix() {
        return ibanPrefix;
    }

    public String getCountryCode() {
        return countryCode;
    }

    public int getRiskWeight() {
        return riskWeight;
    }
}
