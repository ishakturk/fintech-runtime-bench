package com.fintech.ledger.service;

import com.fintech.ledger.config.AppProperties;
import com.fintech.ledger.domain.OutboxEventRecord;
import jakarta.annotation.PreDestroy;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

@Component
public class OutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);
    private static final int BATCH_SIZE = 100;

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final AppProperties properties;
    private final boolean enabled;
    private volatile KafkaProducer<String, String> producer;

    public OutboxPublisher(
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate,
            AppProperties properties
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.properties = properties;
        this.enabled = properties.isApiMode() && properties.outboxEnabled() && !properties.aotTraining();
        if (this.enabled) {
            log.info("Transactional Outbox publisher enabled (brokers={})", properties.kafkaBrokers());
        }
    }

    @Scheduled(fixedDelay = 200)
    public void pollAndPublish() {
        if (!enabled) {
            return;
        }
        try {
            int publishedCount;
            do {
                publishedCount = publishBatch();
            } while (publishedCount == BATCH_SIZE);
        } catch (Exception ex) {
            log.warn("Outbox publisher cycle failed: {}", ex.getMessage());
        }
    }

    private int publishBatch() {
        Integer count = transactionTemplate.execute(status -> {
            List<OutboxEventRecord> events = jdbcTemplate.query(
                    """
                    SELECT id, aggregate_id, topic, event_type, payload::text AS payload_text
                    FROM outbox_events
                    WHERE published_at IS NULL
                    ORDER BY id ASC
                    LIMIT ?
                    FOR UPDATE SKIP LOCKED
                    """,
                    (rs, rowNum) -> new OutboxEventRecord(
                            rs.getLong("id"),
                            rs.getObject("aggregate_id", UUID.class),
                            rs.getString("topic"),
                            rs.getString("event_type"),
                            rs.getString("payload_text")
                    ),
                    BATCH_SIZE
            );

            if (events.isEmpty()) {
                return 0;
            }

            KafkaProducer<String, String> kafka = getOrCreateProducer();
            List<Future<RecordMetadata>> futures = new ArrayList<>(events.size());
            for (OutboxEventRecord event : events) {
                ProducerRecord<String, String> record = new ProducerRecord<>(
                        event.topic(),
                        event.aggregateId().toString(),
                        event.payload()
                );
                futures.add(kafka.send(record));
            }
            kafka.flush();

            List<Object[]> publishedIds = new ArrayList<>(events.size());
            for (int i = 0; i < events.size(); i++) {
                try {
                    futures.get(i).get(5, TimeUnit.SECONDS);
                    publishedIds.add(new Object[]{events.get(i).id()});
                } catch (Exception ex) {
                    throw new IllegalStateException(
                            "Failed to publish outbox event id=" + events.get(i).id(), ex);
                }
            }

            jdbcTemplate.batchUpdate(
                    "UPDATE outbox_events SET published_at = NOW() WHERE id = ?",
                    publishedIds
            );
            return publishedIds.size();
        });

        return count != null ? count : 0;
    }

    private KafkaProducer<String, String> getOrCreateProducer() {
        KafkaProducer<String, String> existing = this.producer;
        if (existing != null) {
            return existing;
        }
        synchronized (this) {
            if (this.producer == null) {
                Properties props = new Properties();
                props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, properties.kafkaBrokers());
                props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
                props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
                props.put(ProducerConfig.ACKS_CONFIG, "all");
                props.put(ProducerConfig.LINGER_MS_CONFIG, "5");
                props.put(ProducerConfig.RETRIES_CONFIG, "3");
                props.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, "5000");
                props.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, "10000");
                props.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, "5000");
                this.producer = new KafkaProducer<>(props);
            }
            return this.producer;
        }
    }

    @PreDestroy
    public void shutdown() {
        KafkaProducer<String, String> existing = this.producer;
        if (existing != null) {
            try {
                existing.close(Duration.ofSeconds(5));
            } catch (Exception ex) {
                log.warn("Error closing Kafka producer: {}", ex.getMessage());
            }
        }
    }
}
