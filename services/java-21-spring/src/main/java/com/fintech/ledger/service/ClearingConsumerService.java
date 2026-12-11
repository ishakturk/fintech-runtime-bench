package com.fintech.ledger.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.ledger.config.AppProperties;
import com.fintech.ledger.dto.ClearingMessage;
import com.fintech.ledger.model.Currency;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
public class ClearingConsumerService {

    private static final Logger log = LoggerFactory.getLogger(ClearingConsumerService.class);
    private static final String CLEARING_TOPIC = "payments.clearing.in";
    private static final BigDecimal DEFAULT_AMOUNT = new BigDecimal("100.00");

    private final AppProperties properties;
    private final SanctionsService sanctionsService;
    private final FeeCalculator feeCalculator;
    private final ObjectMapper objectMapper;
    private final Counter clearingMessagesProcessed;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile KafkaConsumer<String, String> consumer;
    private Thread consumerThread;

    public ClearingConsumerService(
            AppProperties properties,
            SanctionsService sanctionsService,
            FeeCalculator feeCalculator,
            ObjectMapper objectMapper,
            MeterRegistry meterRegistry
    ) {
        this.properties = properties;
        this.sanctionsService = sanctionsService;
        this.feeCalculator = feeCalculator;
        this.objectMapper = objectMapper;
        this.clearingMessagesProcessed = Counter.builder("clearing_messages_processed")
                .description("Total async clearing messages processed from payments.clearing.in")
                .register(meterRegistry);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void startIfConsumerMode() {
        if (!properties.isConsumerMode()) {
            return;
        }
        if (running.compareAndSet(false, true)) {
            this.consumerThread = Thread.ofVirtual()
                    .name("clearing-consumer")
                    .start(this::consumeLoop);
            log.info(
                    "Started async clearing consumer on topic={} group={} brokers={}",
                    CLEARING_TOPIC,
                    properties.kafka().groupId(),
                    properties.kafka().brokers()
            );
        }
    }

    @PreDestroy
    public void stop() {
        running.set(false);
        KafkaConsumer<String, String> active = this.consumer;
        if (active != null) {
            active.wakeup();
        }
        if (consumerThread != null) {
            try {
                consumerThread.join(5000);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void consumeLoop() {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, properties.kafka().brokers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, properties.kafka().groupId());
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        props.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, "500");

        while (running.get()) {
            try (KafkaConsumer<String, String> kafkaConsumer = new KafkaConsumer<>(props)) {
                this.consumer = kafkaConsumer;
                kafkaConsumer.subscribe(List.of(CLEARING_TOPIC));

                while (running.get()) {
                    ConsumerRecords<String, String> records = kafkaConsumer.poll(Duration.ofMillis(250));
                    if (records.isEmpty()) {
                        continue;
                    }

                    int processedInBatch = 0;
                    for (ConsumerRecord<String, String> record : records) {
                        processMessage(record.value());
                        processedInBatch++;
                    }

                    kafkaConsumer.commitSync();
                    clearingMessagesProcessed.increment(processedInBatch);
                }
            } catch (WakeupException ex) {
                if (running.get()) {
                    log.warn("Clearing consumer woke up unexpectedly", ex);
                }
            } catch (Exception ex) {
                if (running.get()) {
                    log.warn("Clearing consumer encountered an error, retrying in 1s: {}", ex.getMessage());
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            } finally {
                this.consumer = null;
            }
        }
        log.info("Async clearing consumer stopped");
    }

    private void processMessage(String payload) {
        if (payload == null || payload.isBlank()) {
            return;
        }
        try {
            ClearingMessage msg = objectMapper.readValue(payload, ClearingMessage.class);

            String fromName = firstNonBlank(msg.fromName(), msg.senderName());
            String toName = firstNonBlank(msg.toName(), msg.receiverName());
            String fromIban = firstNonBlank(msg.fromIban(), msg.senderIban());
            String toIban = firstNonBlank(msg.toIban(), msg.receiverIban());

            sanctionsService.screen(fromName, toName, msg.counterpartyName(), fromIban, toIban);

            Currency sourceCurrency = Currency.parseOrDefault(
                    firstNonBlank(msg.sourceCurrency(), msg.currency()),
                    Currency.USD
            );
            Currency targetCurrency = Currency.parseOrDefault(msg.targetCurrency(), sourceCurrency);
            BigDecimal amount = parseAmountSafe(msg.amount());

            feeCalculator.calculateFee(amount, sourceCurrency, targetCurrency);
        } catch (Exception ex) {
            log.debug("Failed to parse clearing message payload: {}", ex.getMessage());
        }
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        if (b != null && !b.isBlank()) {
            return b;
        }
        return null;
    }

    private static BigDecimal parseAmountSafe(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_AMOUNT;
        }
        try {
            BigDecimal parsed = MoneyFormat.scaleMoney(new BigDecimal(raw.trim()));
            return parsed.compareTo(BigDecimal.ZERO) > 0 ? parsed : DEFAULT_AMOUNT;
        } catch (NumberFormatException ex) {
            return DEFAULT_AMOUNT;
        }
    }
}
