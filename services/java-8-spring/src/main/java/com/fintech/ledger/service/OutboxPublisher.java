package com.fintech.ledger.service;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.fintech.ledger.config.AppProperties;
import com.fintech.ledger.model.OutboxEvent;

@Service
public class OutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);
    private static final int BATCH_SIZE = 100;

    private static final RowMapper<OutboxEvent> OUTBOX_ROW_MAPPER = new RowMapper<OutboxEvent>() {
        @Override
        public OutboxEvent mapRow(ResultSet rs, int rowNum) throws SQLException {
            return new OutboxEvent(
                    rs.getLong("id"),
                    rs.getObject("aggregate_id", UUID.class),
                    rs.getString("topic"),
                    rs.getString("event_type"),
                    rs.getString("payload"),
                    rs.getObject("created_at", OffsetDateTime.class)
            );
        }
    };

    private final AppProperties properties;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final KafkaProducer<String, String> kafkaProducer;

    public OutboxPublisher(
            AppProperties properties,
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            KafkaProducer<String, String> kafkaProducer) {
        this.properties = properties;
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.kafkaProducer = kafkaProducer;
    }

    @Scheduled(fixedDelay = 200)
    public void pollAndPublish() {
        if (!properties.isApiMode() || !properties.isOutboxEnabled()) {
            return;
        }

        try {
            int publishedCount;
            do {
                Integer processed = transactionTemplate.execute(status -> publishBatch());
                publishedCount = processed != null ? processed.intValue() : 0;
            } while (publishedCount == BATCH_SIZE);
        } catch (Exception ex) {
            log.warn("Outbox publisher tick failed: {}", ex.getMessage());
        }
    }

    private Integer publishBatch() {
        List<OutboxEvent> events = jdbcTemplate.query(
                "SELECT id, aggregate_id, topic, event_type, payload::text AS payload, created_at "
                        + "FROM outbox_events WHERE published_at IS NULL "
                        + "ORDER BY id ASC LIMIT ? FOR UPDATE SKIP LOCKED",
                OUTBOX_ROW_MAPPER,
                Integer.valueOf(BATCH_SIZE)
        );
        if (events.isEmpty()) {
            return Integer.valueOf(0);
        }

        List<Future<RecordMetadata>> futures = new ArrayList<Future<RecordMetadata>>(events.size());
        for (OutboxEvent event : events) {
            ProducerRecord<String, String> record = new ProducerRecord<String, String>(
                    event.getTopic(),
                    event.getAggregateId().toString(),
                    event.getPayload()
            );
            futures.add(kafkaProducer.send(record));
        }
        kafkaProducer.flush();

        final List<Long> publishedIds = new ArrayList<Long>(events.size());
        for (int i = 0; i < events.size(); i++) {
            try {
                futures.get(i).get(5, TimeUnit.SECONDS);
                publishedIds.add(Long.valueOf(events.get(i).getId()));
            } catch (Exception ex) {
                log.warn(
                        "Failed to publish outbox event id={} topic={}: {}",
                        events.get(i).getId(),
                        events.get(i).getTopic(),
                        ex.getMessage()
                );
            }
        }

        if (!publishedIds.isEmpty()) {
            jdbcTemplate.batchUpdate(
                    "UPDATE outbox_events SET published_at = NOW() WHERE id = ?",
                    new BatchPreparedStatementSetter() {
                        @Override
                        public void setValues(PreparedStatement ps, int i) throws SQLException {
                            ps.setLong(1, publishedIds.get(i).longValue());
                        }

                        @Override
                        public int getBatchSize() {
                            return publishedIds.size();
                        }
                    }
            );
        }

        return Integer.valueOf(publishedIds.size());
    }
}
