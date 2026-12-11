package com.fintech.ledger.model;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

public record AccountRow(
        UUID id,
        String ownerName,
        String iban,
        Currency currency,
        String accountType,
        BigDecimal balance,
        String riskTier,
        OffsetDateTime createdAt
) {}
