package com.fintech.ledger.domain;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

public record AccountRecord(
        UUID id,
        String ownerName,
        String iban,
        Currency currency,
        BigDecimal balance,
        String riskTier,
        OffsetDateTime createdAt
) {
}
