package com.fintech.ledger.domain;

import java.util.UUID;

public record OutboxEventRecord(
        long id,
        UUID aggregateId,
        String topic,
        String eventType,
        String payload
) {
}
