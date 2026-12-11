package com.fintech.ledger.service;

import com.fintech.ledger.config.AppProperties;
import com.fintech.ledger.model.OutboxEventRow;
import jakarta.annotation.PostConstruct;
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
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

@Service
public class OutboxPublisherService {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisherService.class);
    private static final int BATCH_SIZE = 100;
    private static final int MAX_BATCHES_PER_TICK = 10;

    private final AppProperties properties;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;

    private KafkaProducer<String, String> producer;

    public OutboxPublisherService(
            AppProperties properties,
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate
    ) {
        this.properties = properties;
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
    }

    @PostConstruct
    public void init() {
        if (!properties.isApiMode() || !properties.outboxEnabled()) {
            log.info("Outbox publisher disabled (mode={}, outboxEnabled={})", properties.mode(), properties.outboxEnabled());
            return;
        }

        Properties props = new Properties();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, properties.kafka().brokers());
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        props.put(ProducerConfig.RETRIES_CONFIG, 3);
        props.put(ProducerConfig.LINGER_MS_CONFIG, 5);
        props.put(ProducerConfig.BATCH_SIZE_CONFIG, 16384);
        props.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, 5000);
        props.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 5000);
        props.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 15000);

        this.producer = new KafkaProducer<>(props);
        log.info("Transactional outbox publisher initialized for brokers={}", properties.kafka().brokers());
    }

    @PreDestroy
    public void shutdown() {
        if (this.producer != null) {
            try {
                this.producer.close(Duration.ofSeconds(5));
            } catch (Exception ex) {
                log.warn("Error closing Kafka outbox producer: {}", ex.getMessage());
            }
        }
    }

    @Scheduled(fixedDelay = 200)
    public void pollAndPublish() {
        if (this.producer == null) {
            return;
        }

        try {
            for (int batch = 0; batch < MAX_BATCHES_PER_TICK; batch++) {
                Integer published = transactionTemplate.execute(status -> publishBatch());
                if (published == null || published < BATCH_SIZE) {
                    break;
                }
            }
        } catch (Exception ex) {
            log.warn("Outbox publish cycle failed (will retry): {}", ex.getMessage());
        }
    }

    private int publishBatch() {
        List<OutboxEventRow> events = jdbcTemplate.query(
                """
                SELECT id, aggregate_id, topic, event_type, payload::text AS payload
                FROM outbox_events
                WHERE published_at IS NULL
                ORDER BY id ASC
                LIMIT ?
                FOR UPDATE SKIP LOCKED
                """,
                (rs, rowNum) -> new OutboxEventRow(
                        rs.getLong("id"),
                        rs.getObject("aggregate_id", UUID.class),
                        rs.getString("topic"),
                        rs.getString("event_type"),
                        rs.getString("payload")
                ),
                BATCH_SIZE
        );

        if (events.isEmpty()) {
            return 0;
        }

        List<Future<RecordMetadata>> futures = new ArrayList<>(events.size());
        for (OutboxEventRow event : events) {
            ProducerRecord<String, String> record = new ProducerRecord<>(
                    event.topic(),
                    event.aggregateId().toString(),
                    event.payload()
            );
            futures.add(producer.send(record));
        }

        producer.flush();

        for (Future<RecordMetadata> future : futures) {
            try {
                future.get(10, TimeUnit.SECONDS);
            } catch (Exception ex) {
                throw new IllegalStateException("Failed to publish outbox event to Redpanda", ex);
            }
        }

        List<Object[]> idArgs = events.stream()
                .map(e -> new Object[]{e.id()})
                .toList();

        jdbcTemplate.batchUpdate(
                "UPDATE outbox_events SET published_at = NOW() WHERE id = ?",
                idArgs
        );

        return events.size();
    }
}
