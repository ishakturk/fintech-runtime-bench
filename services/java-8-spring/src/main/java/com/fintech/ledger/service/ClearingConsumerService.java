package com.fintech.ledger.service;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Collections;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.ledger.config.AppProperties;
import com.fintech.ledger.model.ClearingMessage;
import com.fintech.ledger.model.Currency;
import com.fintech.ledger.util.MoneyUtil;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

@Service
public class ClearingConsumerService implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(ClearingConsumerService.class);
    private static final String CLEARING_TOPIC = "payments.clearing.in";
    private static final BigDecimal DEFAULT_AMOUNT = new BigDecimal("100.00");

    private final AppProperties properties;
    private final SanctionsService sanctionsService;
    private final ObjectMapper objectMapper;
    private final Counter clearingProcessedCounter;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile KafkaConsumer<String, String> consumer;
    private volatile Thread consumerThread;

    public ClearingConsumerService(
            AppProperties properties,
            SanctionsService sanctionsService,
            ObjectMapper objectMapper,
            MeterRegistry meterRegistry) {
        this.properties = properties;
        this.sanctionsService = sanctionsService;
        this.objectMapper = objectMapper;
        // Micrometer Prometheus registry automatically appends "_total" for Counter metrics,
        // exposing this metric as "clearing_messages_processed_total".
        this.clearingProcessedCounter = Counter.builder("clearing_messages_processed")
                .description("Total number of clearing messages processed from payments.clearing.in")
                .register(meterRegistry);
    }

    @Override
    public void start() {
        if (!properties.isConsumerMode()) {
            return;
        }
        if (!running.compareAndSet(false, true)) {
            return;
        }

        consumerThread = new Thread(this::consumeLoop, "clearing-consumer");
        consumerThread.setDaemon(false);
        consumerThread.start();
        log.info(
                "Started async clearing consumer on topic={} group={} brokers={}",
                CLEARING_TOPIC,
                properties.getKafkaGroupId(),
                properties.getKafkaBrokers()
        );
    }

    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        KafkaConsumer<String, String> activeConsumer = this.consumer;
        if (activeConsumer != null) {
            activeConsumer.wakeup();
        }
        Thread thread = this.consumerThread;
        if (thread != null) {
            try {
                thread.join(5000);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    private void consumeLoop() {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, properties.getKafkaBrokers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, properties.getKafkaGroupId());
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, "500");

        KafkaConsumer<String, String> localConsumer = new KafkaConsumer<String, String>(props);
        this.consumer = localConsumer;

        try {
            localConsumer.subscribe(Collections.singletonList(CLEARING_TOPIC));

            while (running.get()) {
                try {
                    ConsumerRecords<String, String> records = localConsumer.poll(Duration.ofMillis(250));
                    if (records.isEmpty()) {
                        continue;
                    }

                    int batchCount = 0;
                    for (ConsumerRecord<String, String> record : records) {
                        processRecord(record.value());
                        batchCount++;
                    }

                    if (batchCount > 0) {
                        localConsumer.commitSync();
                        clearingProcessedCounter.increment(batchCount);
                    }
                } catch (WakeupException ex) {
                    if (!running.get()) {
                        break;
                    }
                } catch (Exception ex) {
                    log.warn("Error in clearing consumer poll loop: {}", ex.getMessage());
                    try {
                        Thread.sleep(500);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        } finally {
            try {
                localConsumer.close(Duration.ofSeconds(5));
            } catch (Exception ex) {
                log.warn("Error closing clearing KafkaConsumer: {}", ex.getMessage());
            }
            this.consumer = null;
            log.info("Stopped async clearing consumer");
        }
    }

    private void processRecord(String payload) {
        if (payload == null || payload.trim().isEmpty()) {
            return;
        }
        try {
            ClearingMessage msg = objectMapper.readValue(payload, ClearingMessage.class);

            // 1. Run in-memory 50k sanctions screening check
            sanctionsService.maxRiskWeight(
                    msg.getSenderName(),
                    msg.getReceiverName(),
                    msg.getCounterpartyName(),
                    msg.getSenderIban(),
                    msg.getReceiverIban()
            );

            // 2. Run exact BigDecimal fee calculation check
            Currency sourceCurrency = Currency.parse(msg.getSourceCurrency());
            if (sourceCurrency == null) {
                sourceCurrency = Currency.USD;
            }
            Currency targetCurrency = Currency.parse(msg.getTargetCurrency());
            if (targetCurrency == null) {
                targetCurrency = sourceCurrency;
            }
            BigDecimal amount = MoneyUtil.parseAmount(msg.getAmount());
            if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
                amount = DEFAULT_AMOUNT;
            }
            MoneyUtil.calculateFee(amount, sourceCurrency, targetCurrency);
        } catch (Exception ex) {
            log.debug("Failed to parse clearing message payload: {}", ex.getMessage());
        }
    }
}
