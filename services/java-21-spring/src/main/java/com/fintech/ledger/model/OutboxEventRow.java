package com.fintech.ledger.model;

import java.util.UUID;

public record OutboxEventRow(
        long id,
        UUID aggregateId,
        String topic,
        String eventType,
        String payload
) {}
