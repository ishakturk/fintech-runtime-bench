package com.fintech.ledger.domain;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

public record LedgerEntryRecord(
        long id,
        UUID transferId,
        UUID accountId,
        String entryType,
        String legType,
        Currency currency,
        BigDecimal amount,
        OffsetDateTime createdAt
) {
}
