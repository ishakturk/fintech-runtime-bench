package com.fintech.ledger.model;

import java.time.OffsetDateTime;
import java.util.UUID;

public class OutboxEvent {

    private final long id;
    private final UUID aggregateId;
    private final String topic;
    private final String eventType;
    private final String payload;
    private final OffsetDateTime createdAt;

    public OutboxEvent(
            long id,
            UUID aggregateId,
            String topic,
            String eventType,
            String payload,
            OffsetDateTime createdAt) {
        this.id = id;
        this.aggregateId = aggregateId;
        this.topic = topic;
        this.eventType = eventType;
        this.payload = payload;
        this.createdAt = createdAt;
    }

    public long getId() {
        return id;
    }

    public UUID getAggregateId() {
        return aggregateId;
    }

    public String getTopic() {
        return topic;
    }

    public String getEventType() {
        return eventType;
    }

    public String getPayload() {
        return payload;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }
}
