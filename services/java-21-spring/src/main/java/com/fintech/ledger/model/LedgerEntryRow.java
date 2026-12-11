package com.fintech.ledger.model;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

public record LedgerEntryRow(
        long id,
        UUID transferId,
        UUID accountId,
        String entryType,
        String legType,
        Currency currency,
        BigDecimal amount,
        OffsetDateTime createdAt
) {}
